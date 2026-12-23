# Picture series and video clips on the phone

A phone with the benchlink app watches a display for hours by itself: it takes a picture every few
seconds, or only when the watched part changes, and keeps them on the phone. It goes on with the
screen off and without a connection. The pictures are read as **contact sheets**: many of them with
their times on one picture, for the whole series or any part of it.

Nothing is stored in the cloud: a person looks at the sheets and downloads the pictures in the
dashboard (device page, *Picture series*), and AI agents read sheets and single pictures.

## Actions (trait `series/1`)

All of them belong to the category `camera`: the choice for AI agents and the app's switch for the
camera count for them.

| Action | Access | What it does |
|---|---|---|
| `series_start` | explicit, free allowed, mutating | Starts one and answers with its first picture. `every_s` (default 10), `max_hours` (default 12, most 72), `max_pictures` (default and most 10000), `name`, and the picture itself as in `capture`: `camera`, `width`, `height`, `quality`, `light`, `crop`, `focus_m`, `exposure_ev`, `exposure_ms`, `iso`, `white_balance`. |
| `clip_record` | explicit, free allowed, mutating | Films a short video (phones whose camera can; below) and answers with an overview of its frames. |
| `long_exposure` | explicit, free allowed, mutating | Collects light for seconds to hours (phones with exposure by hand; below) and answers with an ordinary picture to check the aim. |
| `series_stop` | normal, mutating | Ends it. |
| `series_list` | normal | The series, newest first, and the space they take. |
| `series_info` | normal | One series: how it was taken, when each picture was, problems. |
| `series_sheet` | explicit, free allowed | A contact sheet: at most `count` pictures (default 20, most 60) spread evenly over `from_s`–`to_s` or `from_n`–`to_n`, each with its number and time. |
| `series_picture` | explicit, free allowed | One picture at full size, by `n` or `at_s`. |
| `series_keep` | normal, mutating | Keeps a series from being deleted to make room (`keep: false` lets it go again). |
| `series_delete` | dashboard, mutating | Deletes one with its pictures. |
| `series_read` | dashboard | A piece (at most 1 MiB) of a file, for the download. |

Without `series`, the reading actions take the newest one. A running series can be read. All times
are seconds since its start.

**On change.** With `on_change` (where the phone's camera can deliver frames) the camera stays on and
the phone compares small brightness grids about five times a second. A change of `sensitivity_percent`
of the area (default 2 %) by more than `level` gives a picture: the frame of the change itself, at most
one per `every_s` (default 1). Changes that come faster wait: the last state always gets its picture.
The second picture shows how the area looked when the watching began (a few seconds after the first one),
whether it changed or not.
Give a `crop` around the display, else anything that moves counts. The exposure is held for ten
minutes at a time and then set again, so daylight does not matter much. The camera staying on warms
the phone and needs power: connect a charger for hours of it.

**Others at the camera.** A picture or measurement asked for meanwhile gets the camera in between; a
regular series leaves out the pictures it could not take. A camera that is in use by another app is
tried again; `series_info` lists such problems and how many pictures failed.

## Video clips

`clip_record` films up to 30 s (default 2) to look at a quick movement frame by frame: a relay, a
spring, a drop. A clip is kept, listed, read and deleted like a picture series; its pictures are the
frames of its video.

- `fps` and `height` offer what the phone's cameras report: their steady frame rates (often 30 and 60)
  and Android's high-speed video (120, 240 or more) where the phone gives it to apps. Some phones keep
  it for their own camera app. Default: the fastest, at the largest size up to 1080 lines.
- `light`, `exposure_ev` and `white_balance` work at every rate; `focus_m`, `exposure_ms` and `iso` only
  at the normal ones: in high-speed video the camera sets focus and exposure itself.
- High rates need much light: a frame at 240 fps gets at most 4 ms of it.
- Every frame has the time the camera gave it (`frames.csv`). `fps` in the answer is the rate measured
  from them, `missed_frames` the gaps in them.
- With a telephoto camera (`back_3x`, ...) `lens`, `lens_by`, `zoom` and `lens_note` say whose lens filmed
  it and how the app got it, as for a picture ([camera/1](traits/README.md)).
- `series_sheet` with `from_n`/`to_n` or `from_s`/`to_s` shows the frames of a moment with their times in
  ms, `crop` only a part of them, larger; `series_picture` gives one frame.
- The dashboard downloads the video itself (MP4, without sound).

## Long exposures

`long_exposure` is for what is far too faint or slow for one picture: stars, a faint point of light, light
trails. No phone camera exposes for minutes, and one bright light would spoil an hour of it. So the phone takes
one long frame after the other in the background and puts them together itself.

- `seconds`: 1 to 43200 (12 hours). Above 60 s it does not start at once: it answers `started: false` with
  `would_take` ("1 h") and `until` ("00:50", the phone's time), and starts when asked again with the same
  number as `confirm_seconds`. So a wrong number does not take the camera for hours.
- `combine`: `sum` (default) adds the light up, as in one exposure of that length; faint things stand out more
  and more from the noise. The picture is as bright as the whole sum, or less where that would wash it out:
  `bright_as_s` says how long one exposure would have been for its brightness. `brightest` keeps every point as
  bright as it ever was: star trails, a moving light, without the background getting brighter.
- Each frame: `exposure_ms` and `iso` by hand, else chosen from the brightness, up to 10 s each. `exposure_ms` by hand goes up to 30000. Many cameras
  expose longer than they state (a Galaxy S24 Ultra states 0.1 s and does 30 s), so that is tried; where the
  camera's report says otherwise, the frames are planned anew with what it really does. `long` in `series_info` tells
  the `frames`, their `frame_ms` and `frame_iso`, and the light collected (`light_s`).
- `focus_m`: give it in the dark, where the autofocus finds nothing (100 for stars and everything far away).
- It is kept and read like a picture series. The first picture is the ordinary one, then come up to 60 with the
  light so far (at most one every 10 s); the last one is the result (`series_picture` without `n`). `series_stop` ends it early and keeps
  what is there. Meanwhile nobody else can use the camera, and is told until when.
- The phone has to stand still, for long ones with a charger. The stars move: they become short lines after some
  15 s (with a 5x lens after 4), in `sum` as in `brightest`; the frames are not turned to follow them.
- A lost camera (another app opened it) is tried again and the light goes on being added; `problems` says so.
  After some 20 tries in a row it ends with what it has, and `ended_by` says why instead of `complete`.

A single picture may be exposed longer than the camera states as well: `capture` with `exposure_ms` up to 30000; the
result says how long it really was.

## Files

| File | Content |
|---|---|
| `series.json` | name, start, length, why it ended, how it was taken, problems |
| `pictures.mjpeg` | the pictures (JPEG), one after the other |
| `pictures.csv` | `t_s,offset,bytes,width,height,changed_percent`: when each was taken and where it lies in `pictures.mjpeg` |

A video clip has `series.json`, `video.mp4` and `frames.csv` (`t_s` per frame) instead.

The dashboard's *Download all* cuts them into single files again and saves a ZIP.

## Limits

- One series or long exposure at a time, next to a session recording if wanted.
- A camera needs about 2 s for a picture (up to 5 s exposed by hand or with a telephoto lens, more where its focus is slow), so a regular series faster than that takes as many as it can.
- All series together take at most 2 GB, and never more than half of the free storage they could have
  (sessions count on their own). When that is full, the oldest are deleted first, except kept ones and
  the one running. A picture of 1280 × 720 is roughly 100 to 300 kB.
- Turning a feature on or off in the app, or pausing it, ends a running series; its pictures stay. The
  same after a crash or an empty battery.
- Android 11 and later: the camera works in the background only once the app was opened after a
  restart of the phone.
