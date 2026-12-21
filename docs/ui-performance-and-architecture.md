# GeoCam UI Performance and Architecture Proposal

## Purpose and scope

This is a code-based analysis of the current UI and gallery implementation,
with a proposed, incremental path to smoother photo swiping and a more
maintainable architecture. It is not a measured performance report: the
repository environment used for this review has no Android SDK, emulator, or
device attached. The suspected contributors below should be confirmed with
profiling on representative phones before and after implementation.

The current component design is documented in
[`architecture.md`](architecture.md).

## Implementation status

The accompanying implementation change applies the first low-risk
optimizations identified below:

- Extracts page and thumbnail decoding into `GalleryImageLoader`, limits
  decode concurrency to two with a separate visible-image lane,
  deduplicates same-key in-flight requests, cancels obsolete neighbor
  prefetch in favor of one page in the swipe direction, retains a bounded
  cache across gallery openings, and checks a
  recycled view's URI before displaying a result.
- Removes the gallery's `setImageURI` fallback and uses explicit loading and
  error visuals. The camera-screen thumbnail uses `ContentResolver.loadThumbnail`
  on Android 10+ and sampled decoding on older versions.
- Coalesces location-overlay updates to the latest pending location, avoids
  map recenter/redraw work for movement under five metres, renders
  coordinates/time/note without waiting for reverse geocoding, and serializes
  address requests with distance and retry throttling.
- Detects an intentional drag of the satellite map and recenters it to the
  latest valid GPS fix shortly after the drag ends; taps do not trigger this.

These are implementation changes, not proof of smoother frame times. Device
profiling, agreed performance budgets, and comparison against a baseline
remain necessary. A full ViewModel migration, adoption of an image-loader
dependency, and moving map snapshot work are intentionally deferred until
profiling identifies a benefit and the behavior can be validated.

## Current implementation and likely sources of jank

### Gallery image loading

`SwipeableGalleryController` displays one full-screen image per
`RecyclerView` page and decodes sampled bitmaps using `BitmapFactory`.
Decoding is moved to `Dispatchers.IO`; an `LruCache` stores results and the
immediate neighbors are prefetched. The existing fix also avoids discarding a
successful decode merely because the page view is temporarily detached.

Remaining risks visible in the implementation:

1. **The image loader remains custom.** Its request/cache policy is now
   isolated, but it should be compared with a mature Android image loader
   before expanding custom behavior.
2. **The decode cache limit and two-worker cap are unbenchmarked.** Tune them
   using memory and page-readiness data across target devices.
3. **Decode failure visibility is basic.** The error icon makes failures
   distinguishable from loading, but user-facing retry and error detail are
   not implemented.

These are plausible causes of intermittent black pages or sluggish swipes,
but source inspection alone cannot establish which one dominates. Device
storage latency, image dimensions, memory pressure, and thermal state also
affect the result.

### Other screen work

- The fused-location request still targets an update every 800 ms. Overlay
  requests are now coalesced, map recenter/redraw is distance-gated, and
  reverse geocoding is serialized/throttled. The chosen thresholds still need
  validation against expected location accuracy and product behavior.
- `captureMapViewBitmap()` draws the map view into a new bitmap when capture
  starts. This is synchronous UI work and may cause a capture-time frame
  hitch on slower devices.
- `MainActivity` owns camera setup, location updates, map setup, capture,
  photo dialogs/actions, and UI wiring. This makes it difficult to isolate
  work, test state transitions, or identify which operation is responsible
  for a slow frame.

## How to measure before changing behavior

Profile the same scenarios on a lower/mid-range physical device and a recent
device; include the Android versions the app supports.

1. **Gallery scenarios:** open with a cold cache, swipe repeatedly through
   large photos, reverse direction, pause on a page, and close/reopen.
2. **Camera-screen scenarios:** idle preview with location updates, map tile
   loading, GPS movement, and shutter capture.
3. **Capture evidence:** use Android Studio CPU and Memory profilers and a
   Perfetto/System Trace. Record frame timing/jank, main-thread blocked time,
   image decode duration, active decode count, cache hit rate, memory/GC
   activity, and time from page selection to a drawable being shown.
4. **Compare distributions, not anecdotes:** record median and p95 for
   gallery page readiness and frame time, plus memory usage during a rapid
   swipe. Choose acceptance thresholds from product expectations and the
   target device class before implementation; this repository currently has
   no measured baseline or agreed performance budget.

Macrobenchmark and frame-jank instrumentation can be added after a repeatable
device test setup is available. Do not claim a performance improvement based
only on a successful build or a code change.

## Recommended optimization sequence

### 1. Stabilize and instrument gallery loading

- Replace the adapter's ad-hoc decode/prefetch path with one image-loading
  owner. Evaluate an established Android image loader such as Coil or Glide
  before extending the custom loader; avoid introducing a dependency until
  its lifecycle, URI, sampling, cache, and memory behavior are verified for
  this project.
- Give each request a stable key (photo URI plus requested dimensions/config)
  and share in-flight work so the selected page and neighbor prefetch cannot
  decode the same image concurrently.
- Prioritize the visible page, prefetch only the adjacent page in the swipe
  direction, and cancel work that is no longer near the current page.
- Bind results only when the holder still represents the requested URI.
  Keep cancellation on recycle, and use URI-based stable item IDs so list
  updates and deletes do not unnecessarily rebind unrelated pages.
- Keep all content reads and bitmap decoding off the main thread. Show a
  lightweight loading placeholder while loading and an explicit error
  placeholder on failure; remove the `setImageURI` fallback.
- Size decoded bitmaps to the actual display target. For small system gallery
  thumbnails on supported Android versions, evaluate
  `ContentResolver.loadThumbnail`; retain a sampled-decode fallback for older
  versions.
- Tune cache size and prefetch only from measured memory and page-readiness
  results. Avoid unbounded queues and avoid clearing useful cache entries
  unless memory profiling justifies that policy.

### 2. Reduce competing work on the camera screen

- Separate fast location presentation (coordinates, marker) from reverse
  geocoding. Coalesce address lookups so only one is active and only request
  a new address after a meaningful movement/time threshold; discard stale
  responses.
- Avoid recentering/redrawing the map when the location has not materially
  changed. Verify osmdroid invalidation and tile work in a system trace.
- Load the bottom-left image as a sized thumbnail in the background.
- If profiling shows capture-time jank, move map snapshot preparation away
  from the synchronous click path or provide a bounded/previous snapshot.
  Preserve the intended map/location association in the saved photo when
  doing so.

### 3. Keep UI updates small and lifecycle-aware

- Keep view mutations on the main thread, but perform MediaStore reads,
  geocoding, bitmap decode/transform, EXIF work, and JPEG encoding on
  appropriate background dispatchers.
- Cancel screen-specific work when the screen is stopped/destroyed, and
  ensure background results cannot update a recycled view or stale UI state.
- Make loading, success, and error states explicit instead of silently
  presenting a black page or placeholder as if loading succeeded.

## Architecture recommendation

Use **MVVM with repository boundaries and a small set of use cases**, within
the existing single Android application module. This is a suitable next step
because `MainActivity` currently coordinates unrelated UI, location, map,
camera, and media responsibilities. A multi-module rewrite is not justified
until the app or team grows enough to benefit from independent module builds
and ownership.

```mermaid
flowchart TD
    Views["Activity / UI views"] --> CameraVM["CameraScreenViewModel"]
    Views --> GalleryVM["GalleryViewModel"]
    CameraVM --> Capture["CaptureAndStampPhoto use case"]
    CameraVM --> LocationRepo["LocationRepository"]
    GalleryVM --> PhotoRepo["PhotoRepository"]
    Capture --> CameraController["Lifecycle-bound CameraX controller"]
    Capture --> PhotoRepo
    Capture --> Stamp["Photo stamping / EXIF processor"]
    PhotoRepo --> MediaStore["Android MediaStore"]
    GalleryVM --> ImageLoader["Gallery image loader"]
    ImageLoader --> MediaStore
    LocationRepo --> Fused["Fused Location + Geocoder"]
    Views --> MapView["osmdroid MapView"]
```

### Suggested responsibilities

| Layer | Responsibility |
| --- | --- |
| UI (`MainActivity`, gallery UI) | Inflate/bind views, render state, forward user events, and host lifecycle-bound Android views such as CameraX preview and osmdroid map. Avoid owning query/decode policy. |
| ViewModels | Expose screen state and user actions; retain state across configuration changes; launch/cancel screen work using `viewModelScope`. |
| Use cases | Coordinate a user operation such as capture-and-stamp, opening the gallery, deleting a photo, or refreshing the displayed location. Keep these focused; do not add a generic use-case wrapper for every function. |
| Repositories | Encapsulate MediaStore photo query/save/delete/rename and location/geocoding access. Expose domain-friendly results rather than Android cursor details to UI. |
| Image loading | Own URI-based request identity, in-flight deduplication, bounded decode/prefetch, caching, cancellation, and explicit load states. Prefer a proven image-loader library if its behavior fits. |
| Camera/map adapters | Encapsulate platform integration where helpful, while keeping CameraX and MapView bound to the appropriate Android lifecycle. Do not move view-bound objects into a ViewModel. |

### Incremental migration

1. Measure the baseline and add repeatable gallery/camera performance checks.
2. Extract photo MediaStore operations and image loading behind small
   interfaces; improve the gallery loading path without changing its visual
   behavior.
3. Move location presentation state and geocoding coordination into a
   `CameraScreenViewModel` and `LocationRepository`.
4. Extract capture/stamping orchestration while leaving CameraX preview and
   map views lifecycle-bound to the Activity/UI.
5. Re-profile each stage and retain only changes that improve measured
   responsiveness without regressing image quality, metadata, battery, or
   memory use.

## Acceptance criteria for a future implementation PR

- Rapid bidirectional swiping never shows the wrong photo, a stale decode, or
  an unexplained black page.
- Selected-page decoding is not duplicated by prefetch for the same URI and
  target size; prefetch remains bounded and is cancellable.
- No full-resolution image decode or synchronous image URI load occurs on the
  main thread in gallery or thumbnail paths.
- Gallery page-readiness and frame-jank metrics improve against the recorded
  baseline on the agreed devices; memory and capture behavior do not regress
  beyond agreed budgets.
- Location/geocoding work is coalesced and stale responses cannot overwrite
  the latest display state.
- Capture output still contains the expected map/location overlay, JPEG
  quality selection, and GPS EXIF metadata.
