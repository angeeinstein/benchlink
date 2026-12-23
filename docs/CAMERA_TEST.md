# Testing a phone's cameras

Two actions of the app's camera for finding out how a phone's cameras behave, without a new version of the app for
every idea, e.g. on a phone type nobody has tried yet. For pictures use `capture`: these two are marked `advanced`
(docs/PROTOCOL.md section 3.1), so an AI agent gets only their names at first and the dashboard keeps them folded.

## camera_test

Runs one camera session step by step and answers with small pictures and what the camera reported on the way. Access as
for `capture` (`explicit`), and an emergency stop ends it.

```json
{
  "camera": "back_5x",
  "steps": [
    {"set": {"android.control.afMode": 1}, "for_ms": 1000},
    {"once": {"android.control.afTrigger": 1}, "for_ms": 4000,
     "until": {"key": "android.control.afState", "in": [4, 5], "lens": true}, "picture": true},
    {"set": {"android.control.afMode": 0, "android.lens.focusDistance": 3.4}, "for_ms": 800, "picture": true, "all": true}
  ]
}
```

| Argument | |
|---|---|
| `camera`, `open` | the camera, or an Android camera id to open instead |
| `lenses` | one stream from each: `own` (default; the lens of the camera chosen, asked for directly), `none` (the phone chooses), or a `lens_id` of `get_hardware`; at most 3 |
| `zoom`, `width`, `height`, `template` | `template`: `preview` (default), `record` or `still` |
| `light` | the flash LED on throughout; where the owner has not allowed the light it is refused |
| `steps` | see below; at most 30, together at most 120 s and 10 pictures |
| `log` | more reported settings to follow |
| `facts` | also everything the phone says about the camera and these lenses; works without `steps` |
| `picture_side` | longest side of the pictures (default 480) |

A step has `set` (settings from here on), `set_lens` (the same for the lenses themselves, where the phone allows it),
`clear` (names to leave out again), `once` (for a single request, e.g. a trigger), `for_ms` (default 500), `until` (ends it
earlier: the report's `key` has one of the values `in`; `lens: true`: the first lens's own report), `picture` (one of
every stream at its end) and `all` (everything reported then).

Settings have Android's names ([CaptureRequest](https://developer.android.com/reference/android/hardware/camera2/CaptureRequest)),
the maker's own too (`facts` lists them). Ranges and sizes are `[a, b]`; areas `[x, y, w, h]` with an optional weight, on the
sensor, in pixels or in fractions of it. Anything that may switch the flash is refused, scenes included: that is only for
`light`. The maker's own settings could switch it too, so they need a camera whose light may be used.

The answer: `steps` (when, how long, whether `until` was `met`), `pictures` (in order, with `sharpness`), `streams`, and the
`timeline`: `[ms, from, what, value]` whenever something changed (numbers: by more than 3 %).

## camera_tuning

The limits telephoto lenses are used with in the app's own pictures, series and videos (docs/traits/README.md).
Without arguments it tells them, `set` changes some, `reset: true` gives the normal ones back. They are kept in memory only, and for
3 hours after the last change (`normal_again_in_min`): then, or after a new start of the app, the normal ones hold again.
Only phones with a telephoto lens have this action. Results say `tuned: true` while they are not the normal ones.

| Limit | Normal | |
|---|---|---|
| `own_focus_ms` | 3500 | how long the lens may focus by itself, where no search is asked for at once |
| `search_ms` | 5000 | how long a search asked for may take (a second one at most 3500); 0: none |
| `from_near` | true | such a search starts at the nearest distance the lens says it can focus, then four times nearer; `false`: where the lens stands |
| `blur_below` | 0.25 | a picture with a `sharpness` below is blurred; 0: not checked |
| `pause_ms` | 30000 | how long the lens is not asked again after no focus |
| `direct` | `auto` | `always`: the lens itself, also without a focus; `never`: by zoom only |
| `near` | true | try a `focus_m` nearer than the lens says it can |
| `keys` | {} | settings on every request to the lens itself |
