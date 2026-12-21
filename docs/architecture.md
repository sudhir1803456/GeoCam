# GeoCam Architecture

This document describes the current implementation in the Android app. It is
intended as a practical HLD (high-level design) and LLD (low-level design), not
as a proposed target architecture.

## 1. High-Level Design (HLD)

### System context

GeoCam is a single-Activity Android application. It combines a live camera
preview, GPS/location information, a satellite map, and a gallery of captured
photos. Captured images are written to Android `MediaStore`; the app does not
keep a separate photo database.

```mermaid
flowchart LR
    User --> MainActivity
    MainActivity --> CameraX
    MainActivity --> FusedLocation["Google Fused Location"]
    MainActivity --> Map["osmdroid + ArcGIS imagery tiles"]
    MainActivity --> GeoLocationHelper
    MainActivity --> PhotoStamper
    PhotoStamper --> MediaStore
    MainActivity --> SwipeableGalleryController
    SwipeableGalleryController --> GalleryImageLoader
    GalleryImageLoader --> MediaStore
    SwipeableGalleryController --> AndroidActions["Android share / print"]
```

### Main components

| Component | Responsibility |
| --- | --- |
| `MainActivity` | Owns the screen and coordinates permissions, camera lifecycle, location updates, map, capture, and gallery callbacks. |
| `GeoLocationHelper` | Checks whether a location is mock, reverse-geocodes coordinates where available, and builds the location text used on a photo. |
| `PhotoStamper` | Composes the captured image with the map snapshot and location card, embeds GPS EXIF metadata, and saves the JPEG. |
| `SwipeableGalleryController` | Queries saved photos, displays them in a horizontal pager, handles photo actions, and coordinates page loading. |
| `GalleryImageLoader` | Decodes and caches gallery images off the main thread, deduplicates in-flight requests, bounds concurrent decoding, and manages nearby-page prefetch. |
| Android / external services | CameraX supplies camera frames; Google Play Services supplies fused location; Geocoder supplies addresses; MediaStore stores photos; osmdroid displays map tiles. |

### Capture and storage flow

1. `MainActivity` requests camera and location permissions and starts CameraX
   and location updates.
2. Location updates move the map marker and refresh the location overlay. The
   shutter is enabled only when the reported accuracy is at most 10 metres;
   mock locations are rejected.
3. On capture, the app snapshots the map and receives a CameraX `ImageProxy`.
   It rotates the frame according to the camera metadata and gets the latest
   `GeoStampData`.
4. `PhotoStamper` draws the GeoCam badge, map snapshot, address, coordinates,
   timestamp, and note over the photo. It writes GPS coordinates to EXIF and
   inserts the JPEG in `Pictures/GeoCam` through MediaStore.
5. The saved MediaStore URI is used to update the thumbnail and later to
   display, share, print, rename, or delete the photo.

### Gallery flow

The thumbnail opens `SwipeableGalleryController`. It queries MediaStore for
non-empty GeoCam-folder images, newest first, then displays each URI as a
full-screen page. Camera and location updates are stopped while the overlay is
open and restarted when it closes. `GalleryImageLoader` decodes images off the
main thread with at most two decode operations in parallel, shares in-flight
requests with the same URI and target size, caches results, and cancels
obsolete neighbor prefetch. A page displays a loading background or an error
icon instead of falling back to `ImageView.setImageURI`. Successful decodes
are cached even if RecyclerView has not attached the page's view yet.

## 2. Low-Level Design (LLD)

### `MainActivity`

`MainActivity` is the composition root and UI/lifecycle owner:

- Binds views from `activity_main.xml` and initializes the map, camera, flash
  button, gesture handling, and `SwipeableGalleryController`.
- Requests `CAMERA`, `ACCESS_FINE_LOCATION`, and `ACCESS_COARSE_LOCATION`.
- Uses CameraX `Preview` and `ImageCapture`, bound to the Activity lifecycle.
- Requests fused location updates at an 800 ms interval with a 500 ms minimum
  interval; uses location accuracy to enable or disable capture.
- Controls camera gestures: pinch to zoom and a left-edge vertical drag to
  adjust exposure.
- Coalesces location-overlay data updates to the latest pending location,
  renders coordinate/time/note changes immediately, and only
  recenters/redraws the map after meaningful movement. After a user drags the
  satellite map, it recenters to the latest valid GPS fix when the drag ends.
- Supplies callbacks to the gallery controller for pausing/resuming the
  camera and location, refreshing the thumbnail, and delegating photo actions.
- Releases gallery decode jobs and bitmap cache in `onDestroy`.

The map uses osmdroid with a custom online satellite tile source. Tiles are
downloaded on demand and cached under the app cache directory. A map snapshot
is drawn into each captured photo.

### `GeoLocationHelper`

`GeoLocationHelper.buildGeoData(context, location, landNote)` returns
`GeoStampData` containing the city title, address/Plus Code, formatted
coordinates, timestamp, and note. It uses Android `Geocoder` when available,
serializes reverse-geocode requests, refreshes the address after 25 metres of
movement, and retries unavailable results after 30 seconds. It falls back to a
general location label if reverse geocoding is unavailable.
`isLocationMocked(location)` uses the platform mock-location API appropriate
to the Android version.

### `PhotoStamper`

`PhotoStamper.stampAndSaveForRegistry(...)`:

1. Applies the selected `ImageSizeMode` (`ORIGINAL`, `MEDIUM`, or
   `SMALL_500KB`) to choose the image dimensions/quality.
2. Copies the captured bitmap, then draws the GeoCam label and information
   card, including the map snapshot when one is available.
3. Encodes a JPEG, writes GPS EXIF attributes, and inserts it into MediaStore
   as `Pictures/GeoCam/GEOCAM_<timestamp>.jpg` on Android 10 and newer.
4. Returns the MediaStore `Uri` on success, or `null` if it cannot create/save
   the image.

### `SwipeableGalleryController` and `GalleryImageLoader`

- **Photo query:** `fetchSavedPhotos()` runs on `Dispatchers.IO`. On Android
  10+, it selects completed, non-empty images whose relative path or bucket
  name contains/matches GeoCam; on older versions it filters by the file path.
  Results are sorted by `DATE_ADDED DESC`.
- **Pager:** `open()` creates a horizontal `RecyclerView` with a
  `PagerSnapHelper`. Its adapter position is the selected photo index; when
  scrolling settles, the index and `current / total` counter are updated.
- **Image loading:** `GalleryImageLoader` reads image bounds and decodes a
  downsampled bitmap on a bounded IO dispatcher. Its size-bounded cache is
  keyed by URI and target dimensions; simultaneous requests for the same key
  share a single decode. Android 10+ thumbnails use
  `ContentResolver.loadThumbnail`; older versions use sampled bitmap decoding.
- **Prefetch:** Only the adjacent page in the last swipe direction is
  prefetched. Prefetch jobs are tracked and obsolete jobs are cancelled as
  the selected page changes. A separate visible-image lane keeps prefetch
  from occupying all decode capacity.
- **View recycling:** Each `ImageView` has an associated decode `Job` and a
  URI tag. Rebinding/recycling cancels its old job, and a result is rendered
  only if the view still represents that URI. A completed decode is cached
  even if the page view is temporarily detached.
- **Load states:** The page shows a loading background while decoding and an
  error icon if decoding fails; it does not fall back to a synchronous
  `ImageView.setImageURI` load.
- **Actions:** Share uses `ACTION_SEND` with JPEG MIME type and temporary URI
  read permission. Delete confirms before removing the MediaStore item,
  clearing its cache entry, and refreshing the thumbnail. Properties, print,
  and rename are delegated to `MainActivity`.
- **Overlay lifecycle:** Opening the gallery stops camera/location activity.
  Closing it removes the overlay, clears gallery resources, restarts CameraX,
  and resumes location updates when permission is granted.

### Data and lifecycle boundaries

- **Photo identity:** A MediaStore `Uri` is passed between capture, thumbnail,
  gallery, and photo actions; a database row or app-specific file index is not
  maintained.
- **Location state:** Latest location and derived display data are held in
  `MainActivity`; address reuse is held in `GeoLocationHelper`.
- **Bitmap state:** Gallery bitmaps and request/prefetch jobs are owned by
  `GalleryImageLoader`; active work is cancelled when the gallery closes and
  cache/jobs are released when the controller is destroyed. The bounded cache
  is retained between gallery openings for faster revisits.
- **Permissions:** Camera and location are requested at runtime. Image
  collection permissions are declared in the manifest for supported Android
  versions; MediaStore access is used for saved images.

## 3. Key implementation files

- [`MainActivity.kt`](../app/src/main/java/com/example/gpsmapcamera/MainActivity.kt)
- [`GeoLocationHelper.kt`](../app/src/main/java/com/example/gpsmapcamera/GeoLocationHelper.kt)
- [`PhotoStamper.kt`](../app/src/main/java/com/example/gpsmapcamera/PhotoStamper.kt)
- [`SwipeableGalleryController.kt`](../app/src/main/java/com/example/gpsmapcamera/SwipeableGalleryController.kt)
- [`AndroidManifest.xml`](../app/src/main/AndroidManifest.xml)
