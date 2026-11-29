# APSRTC Connect

Android-first APSRTC companion app built with Kotlin and Jetpack Compose.

## Features in this starter
- Search APSRTC stops and find routes that serve both stops using GTFS stop_times.
- Download and cache the APSRTC static GTFS feed.
- Live vehicle positions, feed freshness status and trip updates from Reclaim City.
- Native MapLibre live vehicle map using OpenFreeMap vector tiles and OpenStreetMap data.
- Live bus markers, selected-trip tracking, trip stop markers and route lines.
- APSRTC service-category filters remain selectable even when a category currently has zero live buses.
- English/Telugu interface toggle.
- Favourite route storage on device.
- GitHub Actions debug APK build.

## Data sources
- Static GTFS: https://maps.reclaim.city/gtfs/apsrtc.zip
- Vehicle positions: https://maps.reclaim.city/apsrtc/rt/vehicle_positions.json
- Trip updates: https://maps.reclaim.city/apsrtc/rt/trip_updates.json
- Feed status: https://maps.reclaim.city/apsrtc/rt/status.json
- API documentation: https://api.reclaim.city/docs/#buses

The feed is unofficial and should be shown with freshness information. APSRTC's source refresh is approximately every 60 seconds; the app polls the realtime feeds every 30 seconds and displays feed freshness. Do not present stale positions as live.

## Build locally
Requires JDK 17, Android SDK 35 and Gradle 8.9.

```bash
cd APSRTC-Connect
gradle assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`

## GitHub Actions
Open Actions → Build APSRTC Connect APK → Run workflow. The generated debug APK is available as the `APSRTC-Connect-debug` artifact.

## Notes
- Nearby stops request Android location permission and sort GTFS stops by distance from the device's last known location.
- The map uses MapLibre Native (OpenGL ES), preferring the no-key OpenFreeMap Liberty style and automatically falling back to CARTO Voyager if style/tile loading fails or times out. Map rendering recovery is independent of the APSRTC realtime feeds; bus data is not reloaded when a tile provider fails. Both providers have their own availability and usage policies; no Google Maps key or paid map subscription is used.
- Arrival trip updates are parsed from the GTFS-Realtime JSON mapping and displayed with stop names, expected times and delay when supplied.
- Feed attribution: reclaim.city and OpenStreetMap contributors. Check source licences before commercial distribution.
