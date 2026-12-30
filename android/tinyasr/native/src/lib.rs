//! JNI bindings for tinyasr, for OpenWispr's on-device STT.
//!
//! Why Rust and not a C shim over `include/tinyasr.h`: the C API exposes only free-text
//! context biasing (`tinyasr_file_set_context`, which extracts its own phrases from a chat
//! title/bio/caption). The explicit hotword list — `Transcription::set_context_phrases` —
//! is Rust-only, and it is the feature OpenWispr needs, because it is what turns
//! "open whisper" back into "OpenWispr". So we bind the Rust API directly.
//!
//! Lifetime model: `nativeLoad` leaks a `Box<Models>` and returns the pointer as a jlong.
//! Kotlin owns that handle and must call `nativeFree` exactly once. Every `Transcription`
//! is created and dropped inside a single `nativeTranscribe` call, so its borrow of
//! `Models` never escapes.
//!
//! Every entry point catches panics and converts them into Java exceptions: tinyasr is
//! parsing model files and audio, and a panic unwinding across the FFI boundary would
//! abort the whole app.

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;

use jni::objects::{JClass, JFloatArray, JObjectArray, JString};
use jni::sys::{jfloat, jint, jlong, jobjectArray, jstring};
use jni::JNIEnv;
use tinyasr::{Models, Transcription};

const EXC: &str = "java/lang/IllegalStateException";

/// Join tinyasr's word stream into text. `join` marks a word that attaches to the previous
/// one with no space (punctuation, and mid-word pieces in scripts that need them).
fn words_to_text(words: &[tinyasr::Word]) -> String {
    let mut s = String::new();
    for w in words {
        if !s.is_empty() && !w.join {
            s.push(' ');
        }
        s.push_str(&w.text);
    }
    s
}

/// Run `f`, turning both `Err` and a panic into a thrown Java exception plus `fallback`.
fn guard<T>(env: &mut JNIEnv, fallback: T, f: impl FnOnce(&mut JNIEnv) -> Result<T, String>) -> T {
    let r = catch_unwind(AssertUnwindSafe(|| f(env)));
    match r {
        Ok(Ok(v)) => v,
        Ok(Err(msg)) => {
            let _ = env.throw_new(EXC, msg);
            fallback
        }
        Err(_) => {
            let _ = env.throw_new(EXC, "tinyasr panicked");
            fallback
        }
    }
}

fn jstr(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s).map(|v| v.into()).map_err(|e| format!("bad string: {e}"))
}

#[no_mangle]
pub extern "system" fn Java_com_tinyasr_TinyAsr_nativeLoad(
    mut env: JNIEnv,
    _class: JClass,
    asr: JString,
    vad: JString,
    para: JString,
    threads: jint,
) -> jlong {
    guard(&mut env, 0i64, |env| {
        let asr = jstr(env, &asr)?;
        let vad = jstr(env, &vad)?;
        // `para` is nullable on the Kotlin side: tinypar only affects paragraph splitting.
        let para = if para.is_null() { None } else { Some(jstr(env, &para)?) };

        let mut models = Models::load_file(&asr, &vad).map_err(|e| format!("load {asr}: {e}"))?;
        if let Some(p) = &para {
            models.set_para_file(Some(Path::new(p))).map_err(|e| format!("load {p}: {e}"))?;
        }
        if threads > 0 {
            models.set_threads(threads as usize);
        }
        Ok(Box::into_raw(Box::new(models)) as jlong)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_tinyasr_TinyAsr_nativeFree(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    guard(&mut env, (), |_| {
        if handle != 0 {
            // Safety: the handle came from nativeLoad's Box::into_raw, and Kotlin guarantees
            // a single free (TinyAsr.close() nulls the field under a lock before calling).
            unsafe { drop(Box::from_raw(handle as *mut Models)) };
        }
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_tinyasr_TinyAsr_nativeLangs(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jobjectArray {
    let null = std::ptr::null_mut();
    guard(&mut env, null, |env| {
        if handle == 0 {
            return Err("tinyasr: null handle".into());
        }
        let models = unsafe { &*(handle as *const Models) };
        let langs = models.langs();
        let class = env.find_class("java/lang/String").map_err(|e| e.to_string())?;
        let empty = env.new_string("").map_err(|e| e.to_string())?;
        let arr = env
            .new_object_array(langs.len() as i32, &class, &empty)
            .map_err(|e| e.to_string())?;
        for (i, l) in langs.iter().enumerate() {
            let s = env.new_string(l).map_err(|e| e.to_string())?;
            env.set_object_array_element(&arr, i as i32, &s).map_err(|e| e.to_string())?;
        }
        Ok(arr.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_tinyasr_TinyAsr_nativeTranscribe(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    pcm: JFloatArray,
    lang: JString,
    beam: jint,
    phrases: JObjectArray,
    score: jfloat,
) -> jstring {
    let null = std::ptr::null_mut();
    guard(&mut env, null, |env| {
        if handle == 0 {
            return Err("tinyasr: null handle".into());
        }
        let models = unsafe { &*(handle as *const Models) };
        let lang = jstr(env, &lang)?;

        let n = env.get_array_length(&pcm).map_err(|e| e.to_string())? as usize;
        let mut samples = vec![0f32; n];
        env.get_float_array_region(&pcm, 0, &mut samples).map_err(|e| e.to_string())?;

        // Collect the hotword phrases into owned Strings first; set_context_phrases borrows.
        let mut owned: Vec<String> = Vec::new();
        if !phrases.is_null() {
            let count = env.get_array_length(&phrases).map_err(|e| e.to_string())?;
            for i in 0..count {
                let o = env.get_object_array_element(&phrases, i).map_err(|e| e.to_string())?;
                if o.is_null() {
                    continue;
                }
                let s: String = env.get_string(&JString::from(o)).map_err(|e| e.to_string())?.into();
                let s = s.trim().to_string();
                if !s.is_empty() {
                    owned.push(s);
                }
            }
        }

        let beam = if beam > 0 { beam as usize } else { tinyasr::DEFAULT_BEAM };
        let mut tr = Transcription::new(models, &lang, beam).map_err(|e| format!("tinyasr session: {e}"))?;
        if !owned.is_empty() {
            let refs: Vec<&str> = owned.iter().map(|s| s.as_str()).collect();
            tr.set_context_phrases(&refs, score);
        }
        tr.push(&samples);
        tr.finish();

        let mut words: Vec<tinyasr::Word> = Vec::new();
        for ws in &mut tr {
            words.extend(ws);
        }
        let text = words_to_text(&words);
        env.new_string(&text).map(|s| s.into_raw()).map_err(|e| e.to_string())
    })
}
