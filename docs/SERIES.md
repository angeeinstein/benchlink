# Picture series on the phone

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

## Files

| File | Content |
|---|---|
| `series.json` | name, start, length, why it ended, how it was taken, problems |
| `pictures.mjpeg` | the pictures (JPEG), one after the other |
| `pictures.csv` | `t_s,offset,bytes,width,height,changed_percent`: when each was taken and where it lies in `pictures.mjpeg` |

The dashboard's *Download all* cuts them into single files again and saves a ZIP.

## Limits

- One series at a time, next to a session recording if wanted.
- A camera needs about 2 s for a picture, so a regular series faster than that takes as many as it can.
- All series together take at most 2 GB, and never more than half of the free storage they could have
  (sessions count on their own). When that is full, the oldest are deleted first, except kept ones and
  the one running. A picture of 1280 × 720 is roughly 100 to 300 kB.
- Turning a feature on or off in the app, or pausing it, ends a running series; its pictures stay. The
  same after a crash or an empty battery.
- Android 11 and later: the camera works in the background only once the app was opened after a
  restart of the phone.
