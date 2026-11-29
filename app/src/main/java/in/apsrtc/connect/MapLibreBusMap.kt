package `in`.apsrtc.connect

import android.widget.Toast
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.PolylineOptions
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style

private data class MapStyleProvider(
    val name: String,
    val styleUrl: String? = null,
    val styleJson: String? = null,
    val isOffline: Boolean = false
)

private fun rasterStyle(tileUrl: String, attribution: String): String = """
{
  "version": 8,
  "sources": {
    "base": {
      "type": "raster",
      "tiles": ["$tileUrl"],
      "tileSize": 256,
      "attribution": "$attribution"
    }
  },
  "layers": [
    {"id": "base-raster", "type": "raster", "source": "base", "minzoom": 0, "maxzoom": 19}
  ]
}
""".trimIndent()

// Try independent hosts and rendering formats. The final local style guarantees
// that GPS markers and route overlays still render when every tile network is down.
private val APSRTC_MAP_STYLES = listOf(
    MapStyleProvider("OpenFreeMap vector", styleUrl = "https://tiles.openfreemap.org/styles/liberty"),
    MapStyleProvider("CARTO Voyager vector", styleUrl = "https://basemaps.cartocdn.com/gl/voyager-gl-style/style.json"),
    MapStyleProvider("CARTO raster", styleJson = rasterStyle(
        "https://a.basemaps.cartocdn.com/light_all/{z}/{x}/{y}.png",
        "© OpenStreetMap contributors © CARTO"
    )),
    MapStyleProvider("OpenStreetMap DE raster", styleJson = rasterStyle(
        "https://tile.openstreetmap.de/{z}/{x}/{y}.png",
        "© OpenStreetMap contributors"
    )),
    MapStyleProvider("Offline GPS map", styleJson = """{
      "version": 8,
      "sources": {},
      "layers": [
        {"id": "offline-background", "type": "background", "paint": {"background-color": "#E9EFEC"}}
      ]
    }""", isOffline = true)
)

@Composable
fun MapLibreBusMap(
    modifier: Modifier = Modifier,
    buses: List<LiveBus>,
    tripStops: List<Stop>,
    origin: Stop?,
    destination: Stop?,
    selected: LiveBus?,
    onSelect: (LiveBus?) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var mapView by remember { mutableStateOf<MapView?>(null) }
    var map by remember { mutableStateOf<MapLibreMap?>(null) }
    var mapReady by remember { mutableStateOf(false) }
    var mapError by remember { mutableStateOf(false) }
    var retryCount by remember { mutableStateOf(0) }
    var activeStyleIndex by remember { mutableStateOf(0) }
    var styleAttempt by remember { mutableStateOf(0) }
    var offlineFallback by remember { mutableStateOf(false) }
    var initialCameraSet by remember { mutableStateOf(false) }
    var lastCameraSelection by remember { mutableStateOf<String?>(null) }

    // Keep tile/style recovery local to MapLibre. This never touches TransitRepository
    // or the independently refreshed APSRTC realtime feeds.
    fun loadMapStyle(targetMap: MapLibreMap, startIndex: Int = 0) {
        val lastProviderIndex = APSRTC_MAP_STYLES.lastIndex
        val index = startIndex.coerceIn(0, lastProviderIndex)
        val attempt = styleAttempt + 1
        styleAttempt = attempt
        activeStyleIndex = index
        mapReady = false
        mapError = false
        offlineFallback = false
        val provider = APSRTC_MAP_STYLES[index]
        android.util.Log.i("APSRTC.Map", "Trying map provider: ${provider.name}")
        runCatching {
            val builder = provider.styleUrl?.let { Style.Builder().fromUri(it) }
                ?: Style.Builder().fromJson(provider.styleJson ?: error("Missing map style"))
            targetMap.setStyle(builder) {
                // Ignore callbacks from providers that timed out and were superseded.
                if (styleAttempt == attempt) {
                    mapReady = true
                    mapError = false
                    offlineFallback = provider.isOffline
                    initialCameraSet = false
                    lastCameraSelection = null
                    android.util.Log.i("APSRTC.Map", "Loaded map provider: ${provider.name}")
                    if (provider.isOffline) {
                        Toast.makeText(context, "Map tiles unavailable. Showing GPS positions without the map background.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }.onFailure { error ->
            android.util.Log.e("APSRTC.Map", "Could not start map provider: ${provider.name}", error)
            if (styleAttempt == attempt) {
                if (index < lastProviderIndex) loadMapStyle(targetMap, index + 1)
                else { mapReady = false; mapError = true }
            }
        }
    }
    val latestBuses by rememberUpdatedState(buses)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val pulse = rememberInfiniteTransition(label = "map-skeleton")
    val skeletonAlpha by pulse.animateFloat(
        initialValue = 0.34f,
        targetValue = 0.78f,
        animationSpec = infiniteRepeatable(tween(850), RepeatMode.Reverse),
        label = "skeleton-alpha"
    )

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                MapLibre.getInstance(ctx.applicationContext)
                MapView(ctx).apply {
                    onCreate(null)
                    mapView = this
                    // MapLibre reports asynchronous style/tile failures through MapView.
                    // The Style callback alone only reports successful completion and cannot
                    // explain why a remote style or its tiles failed to load.
                    addOnDidFailLoadingMapListener { errorMessage ->
                        android.util.Log.e("APSRTC.Map", "MapLibre style/tile failure: $errorMessage")
                        val currentMap = map
                        // MapLibre can report an individual missing tile after the style has
                        // loaded. Do not tear down a working map for one transient tile error.
                        // Only advance providers while the initial style is still loading.
                        if (!mapReady && currentMap != null && activeStyleIndex < APSRTC_MAP_STYLES.lastIndex) {
                            loadMapStyle(currentMap, activeStyleIndex + 1)
                        } else if (!mapReady && activeStyleIndex == APSRTC_MAP_STYLES.lastIndex) {
                            mapError = true
                            Toast.makeText(ctx, "Map could not be initialized. Retry to reconnect.", Toast.LENGTH_LONG).show()
                        }
                    }
                    runCatching {
                        getMapAsync { readyMap ->
                            map = readyMap
                            readyMap.uiSettings.setAttributionEnabled(true)
                            readyMap.uiSettings.setLogoEnabled(true)
                            readyMap.setTileCacheEnabled(true)
                            readyMap.setPrefetchesTiles(true)
                            loadMapStyle(readyMap, 0)
                        }
                    }.onFailure {
                        mapError = true
                    }
                }
            },
            update = { }
        )

        if (!mapReady && !mapError) {
            // Animated placeholder keeps the map area visually stable while the style/tiles load.
            Box(
                Modifier.fillMaxSize().background(Color(0xFFE9EFEC)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        color = Color(0xFFD7E3DE).copy(alpha = skeletonAlpha),
                        shape = CircleShape,
                        modifier = Modifier.size(54.dp)
                    ) {}
                    Surface(
                        color = Color(0xFFD7E3DE).copy(alpha = skeletonAlpha),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(0.62f).height(13.dp)
                    ) {}
                    Surface(
                        color = Color(0xFFD7E3DE).copy(alpha = skeletonAlpha * 0.8f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(0.42f).height(9.dp)
                    ) {}
                    Text("Preparing live map…", color = Color(0xFF35534B), style = MaterialTheme.typography.labelLarge)
                    Text("Loading map style and nearby tiles", color = Color(0xFF587068), style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        if (mapError) {
            Surface(
                modifier = Modifier.align(Alignment.Center).padding(16.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f),
                shape = MaterialTheme.shapes.large,
                shadowElevation = 6.dp
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Map renderer could not start", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Live bus data is retained. Retry the map connection.",
                        modifier = Modifier.padding(top = 4.dp, bottom = 10.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Button(onClick = {
                        mapError = false
                        mapReady = false
                        retryCount++
                        activeStyleIndex = 0
                        val currentMap = map
                        if (currentMap != null) loadMapStyle(currentMap, 0)
                        else mapView?.getMapAsync { retryMap ->
                            map = retryMap
                            loadMapStyle(retryMap, 0)
                        } ?: run { mapError = true }
                    }) { Text("Retry map") }
                }
            }
        }

        if (offlineFallback && mapReady) {
            Surface(
                modifier = Modifier.align(Alignment.TopCenter).padding(8.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                shape = RoundedCornerShape(12.dp),
                shadowElevation = 3.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Showing GPS positions. Map tiles are offline.",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall
                    )
                    Button(onClick = {
                        retryCount++
                        loadMapStyle(map ?: return@Button, 0)
                    }) { Text("Retry") }
                }
            }
        }

        Surface(
            modifier = Modifier.align(Alignment.BottomStart).padding(8.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
            shape = MaterialTheme.shapes.small,
            shadowElevation = 2.dp
        ) {
            Text(
                "© OpenStreetMap contributors • OpenFreeMap / CARTO",
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }

    LaunchedEffect(mapReady, mapError, retryCount, activeStyleIndex, styleAttempt) {
        if (!mapReady && !mapError) {
            val attempt = styleAttempt
            delay(9_000)
            if (!mapReady && !mapError && styleAttempt == attempt) {
                val currentMap = map
                if (currentMap != null && activeStyleIndex < APSRTC_MAP_STYLES.lastIndex) {
                    Toast.makeText(context, "Switching to another map provider…", Toast.LENGTH_SHORT).show()
                    loadMapStyle(currentMap, activeStyleIndex + 1)
                } else if (activeStyleIndex == APSRTC_MAP_STYLES.lastIndex) {
                    mapError = true
                    Toast.makeText(context, "Map renderer unavailable. Your bus feed is unaffected.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    LaunchedEffect(mapReady) {
        if (mapReady) Toast.makeText(context, "Map ready", Toast.LENGTH_SHORT).show()
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val view = mapView
        if (view == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> view.onStart()
                    Lifecycle.Event.ON_RESUME -> view.onResume()
                    Lifecycle.Event.ON_PAUSE -> view.onPause()
                    Lifecycle.Event.ON_STOP -> view.onStop()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            val currentState = lifecycleOwner.lifecycle.currentState
            if (currentState.isAtLeast(Lifecycle.State.STARTED)) view.onStart()
            if (currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onResume()
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                runCatching { view.onPause() }
                runCatching { view.onStop() }
                runCatching { view.onDestroy() }
                mapView = null
                map = null
                mapReady = false
                mapError = false
                initialCameraSet = false
            }
        }
    }

    LaunchedEffect(mapReady, buses, tripStops, origin, destination, selected?.id) {
        val readyMap = map ?: return@LaunchedEffect
        if (!mapReady) return@LaunchedEffect

        val allValidBuses = buses.filter { isValidMapPoint(it.lat, it.lon) }
        // Rendering thousands of native annotation views at once can stall low-memory
        // phones. Keep a useful live sample on screen and always retain the selected bus.
        val validBuses = if (selected != null) {
            (allValidBuses.filter { it.id == selected.id } + allValidBuses.filter { it.id != selected.id }.take(999))
        } else allValidBuses.take(1000)
        val validStops = tripStops.filter { isValidMapPoint(it.lat, it.lon) }
        val validEnds = listOfNotNull(origin, destination).filter { isValidMapPoint(it.lat, it.lon) }

        readyMap.clear()
        validBuses.forEach { bus ->
            readyMap.addMarker(
                MarkerOptions()
                    .position(LatLng(bus.lat, bus.lon))
                    .title(bus.label)
                    .snippet("bus:${bus.id}")
            )
        }
        validStops.forEachIndexed { index, stop ->
            readyMap.addMarker(
                MarkerOptions()
                    .position(LatLng(stop.lat, stop.lon))
                    .title("${index + 1}. ${stop.name}")
                    .snippet("stop:${stop.id}")
            )
        }
        validEnds.forEach { stop ->
            readyMap.addMarker(
                MarkerOptions()
                    .position(LatLng(stop.lat, stop.lon))
                    .title(stop.name)
                    .snippet("endpoint:${stop.id}")
            )
        }
        if (validStops.size > 1) {
            readyMap.addPolyline(
                PolylineOptions()
                    .addAll(validStops.map { LatLng(it.lat, it.lon) })
                    .color(android.graphics.Color.rgb(8, 127, 155))
                    .width(4.5f)
            )
        }
        readyMap.setOnMarkerClickListener { marker ->
            val busId = marker.snippet?.takeIf { it.startsWith("bus:") }?.removePrefix("bus:")
            val bus = busId?.let { id -> latestBuses.firstOrNull { it.id == id } }
            if (bus != null) {
                latestOnSelect(bus)
                Toast.makeText(context, "Tracking ${bus.label}", Toast.LENGTH_SHORT).show()
                true
            } else {
                false
            }
        }

        val selectedPoint = selected?.takeIf { isValidMapPoint(it.lat, it.lon) }
        if (selectedPoint != null) {
            if (lastCameraSelection != selectedPoint.id) {
                readyMap.animateCamera(
                    CameraUpdateFactory.newLatLngZoom(LatLng(selectedPoint.lat, selectedPoint.lon), 13.0),
                    350
                )
                lastCameraSelection = selectedPoint.id
            }
        } else {
            lastCameraSelection = null
            if (!initialCameraSet) {
                val cameraPoints = (validBuses.map { LatLng(it.lat, it.lon) } +
                    validStops.map { LatLng(it.lat, it.lon) } +
                    validEnds.map { LatLng(it.lat, it.lon) }).distinct()
                when {
                    cameraPoints.size > 1 -> {
                        val bounds = LatLngBounds.Builder().apply {
                            cameraPoints.forEach { include(it) }
                        }.build()
                        readyMap.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, 56), 350)
                        initialCameraSet = true
                    }
                    cameraPoints.size == 1 -> {
                        readyMap.animateCamera(CameraUpdateFactory.newLatLngZoom(cameraPoints.first(), 10.0), 350)
                        initialCameraSet = true
                    }
                    else -> {
                        readyMap.cameraPosition = org.maplibre.android.camera.CameraPosition.Builder()
                            .target(LatLng(16.5, 80.6))
                            .zoom(6.2)
                            .build()
                    }
                }
            }
        }
    }
}

private fun isValidMapPoint(latitude: Double, longitude: Double): Boolean =
    latitude.isFinite() && longitude.isFinite() &&
        latitude in -85.0..85.0 && longitude in -180.0..180.0 &&
        (latitude != 0.0 || longitude != 0.0)
