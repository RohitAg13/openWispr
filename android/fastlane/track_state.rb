#!/usr/bin/env ruby
# Print what Play actually has on each track, and optionally assert that production is
# serving a particular versionCode.
#
# Why this exists at all: `supply` reports "Track 'internal' doesn't have any releases"
# without showing what it read, which is how #58 went four releases undiagnosed. Printing
# the tracks as Play returns them means a failure carries its own evidence instead of
# needing a re-run to investigate.
#
# Why it asserts: `promote_track` reports success in about three seconds whether or not it
# moved anything, so a silent no-op is indistinguishable from a promote in the log. That is
# why v1.8.0 needed a human to open the Play Console to find out whether the fix had worked.
# With --expect-production the release proves itself.
#
#   ruby fastlane/track_state.rb                          # dump only, never fails
#   ruby fastlane/track_state.rb --expect-production 12    # dump, then assert, exit 1 if not
#
# Reads PLAY_JSON_KEY_FILE for credentials. Takes no paths and reads no project files, which
# is deliberate: #118 was a relative path in this directory resolving against whatever
# directory fastlane had chdir'd into. The expected versionCode is passed in instead.

require "json"
require "googleauth"
require "google/apis/androidpublisher_v3"

PKG = "com.voicerewriter"

# Play's edit API is read-after-write consistent in practice — the v1.4.0 timestamps showed a
# failure at 2s and at 5m15s behaving identically, so lag was never the cause of #58. But a
# verification step that fails the whole release on a single read is a worse bet than one that
# looks twice, and the cost of being wrong here is a red build on a release that shipped fine.
ATTEMPTS = 3
RETRY_SLEEP = 20

expect = nil
if (i = ARGV.index("--expect-production"))
  expect = ARGV[i + 1].to_s.strip
  abort "--expect-production needs a versionCode" if expect.empty?
end

def service
  svc = Google::Apis::AndroidpublisherV3::AndroidPublisherService.new
  svc.authorization = Google::Auth::ServiceAccountCredentials.make_creds(
    json_key_io: File.open(ENV.fetch("PLAY_JSON_KEY_FILE")),
    scope: "https://www.googleapis.com/auth/androidpublisher",
  )
  svc
end

# Returns the parsed tracks, and prints them. One edit per read: an edit is a snapshot, so
# reusing one across retries would re-read the same stale view every time.
def read_tracks(svc)
  edit = svc.insert_edit(PKG)
  tracks = begin
    svc.list_edit_tracks(PKG, edit.id).tracks || []
  rescue => e
    puts "list_edit_tracks: #{e.class}: #{e.message}"
    []
  end
  puts "=== all tracks ==="
  puts JSON.pretty_generate(tracks.map(&:to_h))
  svc.delete_edit(PKG, edit.id)
  tracks
end

# A release counts as serving if Play has it live at all: "completed" is a full rollout,
# "inProgress" is a staged one. release.yml promotes at rollout:1.0, so ours land as
# "completed"; the staged case stays supported because the lane still defaults to 20% when
# a promote is run by hand. "draft" and "halted" deliberately do not count — a draft reaches nobody, and a halted rollout is one somebody stopped on purpose.
SERVING = %w[completed inProgress].freeze

def serving_release(tracks, version_code)
  prod = tracks.find { |t| t.track == "production" }
  return nil unless prod
  (prod.releases || []).find do |r|
    (r.version_codes || []).map(&:to_s).include?(version_code) && SERVING.include?(r.status)
  end
end

svc = service
tracks = nil
found = nil

ATTEMPTS.times do |attempt|
  puts "--- read #{attempt + 1}/#{ATTEMPTS} ---" if expect
  tracks = read_tracks(svc)
  break unless expect
  found = serving_release(tracks, expect)
  break if found
  if attempt < ATTEMPTS - 1
    puts "production is not serving versionCode #{expect} yet — looking again in #{RETRY_SLEEP}s"
    sleep RETRY_SLEEP
  end
end

exit 0 unless expect

if found
  fraction = found.user_fraction ? "#{(found.user_fraction * 100).round}%" : "100%"
  puts "OK: production is serving versionCode #{expect} (status=#{found.status}, rollout=#{fraction})"
  exit 0
end

warn <<~MSG
  FAILED: production is not serving versionCode #{expect}.

  The promote step above reported success, so this is the case it cannot tell apart: a
  promote that moved nothing looks exactly like one that worked (#58). The track dump above
  is what Play actually has.

  Re-running this job is the retry. Note it checks out the tag, so a fix on main does not
  reach an already-tagged run.
MSG
exit 1
