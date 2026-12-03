# Volume normalization, car playback and other changes

What this branch adds to VLC for Android, why, and what still needs testing on
real hardware.

Built and verified to compile against the `debug` flavour (prebuilt
`libvlc-all:3.7.6` and `medialibrary-all:0.13.23` from Maven, no NDK needed).

---

## Why

Music files are mastered at wildly different levels. Played back through Android
Auto, where the volume knob is not somewhere you want to be reaching, that means
constantly riding the volume. VLC already shipped Replay Gain, but it is buried
at the bottom of Audio settings and does nothing at all for files that carry no
Replay Gain tags, which is most of them.

---

## What was verified before building anything

| Question | Answer |
| --- | --- |
| Are the libVLC audio filters actually in the shipped Android binary? | **Yes.** `libvlc.so` from `libvlc-all:3.7.6` contains `compressor-*`, `normvol`, `norm-buff-size`, `norm-max-level`, `gain-value` and the Replay Gain options. |
| Which audio output is used? | **AudioTrack** (and OpenSLES). There is no `aaudio` module in 3.7.6, despite `AOUT_AAUDIO` existing in the Kotlin. |

---

## Volume normalization

Settings → Audio → Volume normalization. Two independent choices.

### What counts as normal

| Profile | Target | For |
| --- | --- | --- |
| Quiet | −23 LUFS | broadcast reference, night listening |
| Standard | −18 LUFS | the reference Replay Gain is built around |
| Streaming | −14 LUFS | matches Spotify, YouTube, Apple Music (default) |
| Car | −11 LUFS | loud and dense, cuts through road noise |
| Custom | −30..−5 LUFS | manual |

### How it gets there

| Method | What it does | Changes apply |
| --- | --- | --- |
| Automatic (default) | measured per-track gain, plus libVLC `compressor` at half strength for anything not measured yet | gain live; compressor on libVLC rebuild |
| Replay Gain tags | libVLC Replay Gain only | on libVLC rebuild |
| Measured loudness | measured per-track gain only | live |
| Dynamic compression | libVLC `compressor` | on libVLC rebuild |
| Volume leveler | libVLC `normvol` (only ever attenuates) | on libVLC rebuild |

Plus strength, peak limiting, a maximum boost, album mode (Replay Gain only), and
whether to apply any of it to video.

Automatic deliberately does **not** run Replay Gain as well. Both compute the same
correction, target minus track loudness, so stacking them applied it twice and
overshot by roughly a factor of two on any track that had both tags and a
measurement. The measurement covers every analysed track rather than only tagged
ones, so it wins. Anyone who wants tags alone can pick Replay Gain tags.

libVLC only reads its audio filter configuration when the instance is created.
The settings screen compares the *derived option lists* before and after a
change and rebuilds libVLC only when they actually differ, so changing something
that only affects the per-track gain never interrupts playback. The manual Replay
Gain controls are greyed out while normalization is on, so there is one source
of truth rather than two contradictory ones.

### How the per-track gain is applied

The measured gain goes through **libVLC's own software volume**
(`PlayerController.setNormalizationGain`), not an Android audio effect.

`PlayerController` keeps the volume the caller asked for and the normalization
factor separately, and re-applies their product whenever either changes. So it
composes with audio focus ducking rather than fighting it, `getVolume` still
returns the number the caller set, and the gain is re-applied at the start of
every track in case libVLC reset its volume when opening new media.

The gain for a track is `target − measured loudness`, then:

- capped at the maximum boost setting
- with peak limiting on, held back so the loudest sample stays at or below −1 dBFS
- clamped to −24..+6 dB overall

The +6 dB ceiling comes from libVLC's volume range (0–200 %), so a maximum boost
set above 6 dB makes no difference in practice. A track with no measurement plays
at its own level: 0 dB, rather than a guess or the previous track's gain.

**Why not an audio effect.** The first version used `DynamicsProcessing` (with
`LoudnessEnhancer` as fallback) on VLC's AudioTrack session, plus a "Device
limiter" method built on it. It produced intermittent silence: fine for a few
tracks, silent on the next. The effect was configured for a fixed two-channel
layout and never rebuilt when the stream changed, and the real channel count is
not something reliably knowable from outside libVLC. The software volume sits
inside the decoding pipeline, has no session to go stale and no channel layout
to match, and the worst it can do is be the wrong volume. `DeviceNormalizer` and
the Device limiter method were removed.

### Loudness analysis

The part that removes the dependency on tags entirely.

`LoudnessMeter` implements ITU-R BS.1770-4 with EBU R128 gating: K-weighting
biquads derived per sample rate, 400 ms blocks at 75 % overlap, then absolute
(−70 LUFS) and relative (−10 LU) gating so fades and quiet passages do not drag
the result down. `LoudnessAnalyzer` drives it from `MediaCodec`, which decodes
far faster than realtime, and always runs on `Dispatchers.Default` whatever the
caller's context.

Results go in a Room table keyed by URI (with an analyzer version, so a change
to the meter can invalidate old results), so a library rescan does not throw
them away. Writes are serialised, and the in-memory cache is only updated once
the row is on disk, so a failed write leaves the track unmeasured rather than
silently lost.

Analysis happens three ways. All three only run while normalization is on with a
method that uses measurements, and "Measure tracks automatically" switches off
the first two.

- **While playing:** the current and next tracks are queued, so the library
  converges on being fully measured as it is listened to.
- **When tracks are added to the library:** a debounced pass queues every
  unmeasured track through a single background worker, so it stays unnoticeable.
- **Full sweep**, from settings: runs in `LoudnessAnalysisService`, a foreground
  service with a progress notification and a stop action. It holds a partial
  wake lock, so it keeps going with the screen off, and resumes from what is
  already on disk.

The full sweep's **performance profile** decides how many tracks decode at once:
Slow (one), Medium (a quarter of the cores), Fast (half, default), Maximum (all),
capped at eight because Android only guarantees a modest number of concurrent
codec instances. A track that fails because no decoder was free is retried one
at a time at the end, rather than being written off as undecodable.

Settings also offers a way to discard all measurements.

**Conformance:** checked against the EBU Tech 3341 test signals. A stereo 1 kHz
sine at −23 dBFS measures −23.0 LUFS to within **0.017 LU**; mono reads 3 dB
below stereo; the result is independent of sample rate.

---

## Android Auto

Normalization applies in the car by construction, because it lives in
`PlaybackService`.

### Normalization switch

There is a normalization switch in the car's playback view, next to shuffle and
repeat, with a preference under Android Auto settings to hide it.

It is only offered for Automatic and Measured loudness, because only the
per-track gain can be switched while a track is playing. Toggling a libVLC filter
needs the instance rebuilt, and `PlaylistManager.restart` stops playback and
reloads the saved playlist, which is not something to do to someone who is
driving. A button that silently did nothing would be worse than no button. In
Automatic, switching off removes the per-track gain at once but the gentle
compressor stays loaded until libVLC is next rebuilt.

### Track list order

Android Auto browse screens have nowhere to put a sort menu, so the order is a
phone preference the car obeys (Settings → Android Auto → Track list order):

- name (A to Z)
- recently added first
- newest file first

That matters more than it sounds. Lists over 800 items are split into pages,
and the first page is usually all anyone scrolls. In date order, pages are
labelled by position ("Tracks 1–800 of 900") rather than by a first-to-last
title range, which would be meaningless. Changing the order notifies the browse
tree, since the car caches it.

**Last added** uses file dates where that ordering is chosen. Library insertion
dates have almost no resolution for a library that arrived in one scan.

A media id carries only a position, so the list the browse screen showed and the
list that position is resolved against must be identical. Both now come from
`MediaSessionBrowser.orderedTracks` and `orderedLastAdded`, shared by browse and
playback. Before that, any order other than the default made a tap play a
different track.

---

## Voice search: "play &lt;track&gt;"

`onPlayFromSearch` never looked at the tracks its own search returned. The
unstructured fallback, which is what a voice assistant sends most of the time,
checked albums, then artists, then playlists, then genres, and gave up.
`SearchAggregate.tracks` was sitting right there unused, so asking for a song by
name played its album, or its artist, or nothing.

**Finding candidates.** The medialibrary search is a plain substring match, and
it was only ever handed the whole utterance, so "alive by pearl jam" matched
nothing. It now tries several phrasings: the structured title from the extras,
the raw utterance, and the utterance with a trailing "by &lt;artist&gt;" removed.
The results are pooled and deduplicated. If every phrasing comes back empty, the
library is ranked directly instead, using the same folding on both sides.

**Ranking.** `VoiceSearchMatcher` ranks candidates by how well they answer the
query rather than trusting a substring match:

- case, accents and punctuation folded away before comparing
- spoken numbers rewritten as digits on both sides, so "two of us" finds
  "2 of us" and "twenty one" finds "21"
- "&" read as "and", so "rock & roll" and "rock and roll" meet
- leading filler such as "play", "the song" and "listen to" removed, while a
  title that really starts with "the" is left alone
- the artist used to disambiguate when the assistant supplies one
- a shorter title beats a longer one, so "Alive" beats "Alive (Remastered 2011)"
- every plausible reading of the utterance is scored, including
  "&lt;title&gt; by &lt;artist&gt;", and the best one wins. Otherwise "stand by me"
  becomes a search for "stand" by an artist called "me".

The car's search results screen uses the same ordering and promotes tracks above
albums and artists when one is a strong match.

**Playing it.** Asking for one specific song no longer shuffles and no longer
replaces the queue. The song is inserted after the current track and started,
following the same "Tapping a track" setting as the lists. It is inserted rather
than jumped to, because jumping to a copy further down a shuffled library would
skip everything in between. Unfocused requests ("play some music") still load
and shuffle the library.

A search that finds nothing now says so. Previously it fell through to resuming
whatever was playing, which looked exactly like success. The query and the
assistant's extras are logged, so a miss can be diagnosed from what was actually
received.

---

## Tapping a track keeps the queue

Tapping one track used to replace the whole queue. During a shuffle-all session
or partway through a playlist, a single tap threw away everything lined up, with
no undo.

Settings → Audio → Tapping a track:

- **Plays now, keeps the queue** (new default)
- **Plays now, keeps a shuffled queue** — only while shuffling
- **Replaces the queue** — the original behaviour

`PlaybackService.playNow` inserts the track directly after the current one and
skips to it, so whatever was coming next still comes next. Because the insert
goes into the already shuffled list rather than regenerating it, a shuffle queue
survives intact. A track already in the queue is jumped to rather than
duplicated. Applies in Android Auto's track list too.

Multi-track actions (play all, play album, play playlist) still replace the
queue, since that is what they explicitly ask for.

---

## Subtitles stay on screen when the video is cropped

In the scale modes that make the video bigger than the screen, subtitles used to
disappear off the bottom. That covers the screen-filling crop mode, and 100 %
with a video larger than the display. libVLC's `VideoHelper` gives the subtitle
surface exactly the same size as the video surface, and subtitles are drawn at
the bottom of that surface, below the visible area.

The app now overrides libVLC's `vlc_video_layout.xml` with the same view ids, so
`VideoHelper` still finds everything. The subtitle surface is a
`SubtitlesSurfaceView`, which takes the size libVLC asks for unless that is
bigger than the visible video area. If it is, the view shrinks evenly to fit,
keeping its aspect ratio so the text is not distorted, and is centred, so
subtitles sit where they would in Best fit. The video surface still scales
exactly as before. Modes that already fit the screen are unchanged. The view
resizes again after rotation, folding or a multi-window resize.

---

## Installing it

Built APKs are attached to the
[GitHub releases](https://github.com/aljaz77/vlc-android/releases).

The `debug` flavour installs as `org.videolan.vlc.debug`, next to a stock VLC
rather than over it. Its launcher icon is deep blue, so the two can be told apart
on the phone and on the car screen.

**Android Auto and sideloaded builds.** Android Auto filters out media apps it
believes were not installed from Google Play. With Android Auto's developer
setting "Unknown sources" on, they are allowed. In practice, though, this build
has been seen to vanish from the car's app list and come back later. Opening it
on the phone while connected then gets a message that the app is not compatible
with Android Auto. That matches Android Auto rejecting the install source, not a
fault in the app. Things to try, in order:

1. Check that "Unknown sources" is still on in Android Auto's developer settings.
   Unlock them by tapping "Version" in Android Auto's settings ten times; an
   Android Auto update can reset them.
2. Install with Play recorded as the installer:
   `adb install -r -i com.android.vending <apk>`. Check what is recorded with
   `adb shell pm list packages -i org.videolan.vlc.debug`.
3. Exempt the app from "Pause app activity if unused" and any OEM battery
   restrictions, such as Samsung's sleeping apps. An app that is only ever used
   through the car can look unused to the phone.

Not yet confirmed which of these is responsible.

---

## Still needs testing on real hardware

- **Everything in the car.** Android Auto behaviour on a real head unit is not
  something that can be verified from a build machine.
- **The per-media video override** (`:audio-filter=` and
  `:audio-replay-gain-mode=none` for video when "apply to video" is off) is the
  one place relying on libVLC accepting an empty per-media option value. If it
  does not, the failure mode is that video gets normalized too.
- **Subtitles in the crop modes** were checked only by building; how they look
  on a real screen, after rotation and in multi-window has not been seen yet.
- **Analysis on low-end devices** runs a second decoder alongside playback. While
  playing it is limited to one track at a time, and it can be switched off.

---

## Build and tests

- `settings.gradle` and two `build.gradle` files now only wire up
  `:libvlcjni:libvlc` and `:medialibrary` when that separate checkout is present,
  so the project configures without the NDK.
- The `:application:vlc-android` unit test source set compiles and runs again.
  It had not compiled for years: its `test-common` helpers had been moved away
  during the 3.4.0 cycle. Those helpers are restored, the tests are brought up to
  date with the current models, and the test JVM gets the `--add-opens` flags
  Mockito and PowerMock need on JDK 9+. `SubtitlesModelTest` is parked in
  `test-disabled/` (see the README there).
- Last run (Gradle 9.3.1, JDK 17): **46 tests, 31 pass, 14 fail, 1 skipped.**
  `LoudnessMeterTest` (7) and `VoiceSearchMatcherTest` (9), which cover this
  branch's code, all pass.
- The 14 failures are environmental. Twelve are Robolectric 4.3.1, which
  refuses `targetSdkVersion` 36 and predates JDK 17; upgrading it is a dependency
  change worth doing on its own. Two are in `ExternalSubRepositoryTest`, which
  never stubs `Uri.parse` and has been broken since at least 3.3.0.

There is no `gradlew` in the tree: it is gitignored, and upstream's
`buildsystem/compile.sh` generates one. Without it, run Gradle directly. The
Android Gradle plugin in use needs **Gradle 9.3.1 or later** (8.14.3 is refused):

```
JAVA_HOME=<jdk-17> <gradle-9.3.1>/bin/gradle :application:vlc-android:testDebugUnitTest
```
