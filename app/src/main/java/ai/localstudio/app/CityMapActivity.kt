package ai.localstudio.app

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ai.localstudio.app.databinding.ActivityCityMapBinding
import ai.localstudio.app.travel.CityCatalog
import ai.localstudio.app.travel.CityMapPacks
import ai.localstudio.app.travel.CityMapStyle
import ai.localstudio.app.travel.CityMapWorld
import ai.localstudio.app.travel.TravelGuideAnswerer
import ai.localstudio.app.travel.TravelGuideData
import ai.localstudio.app.travel.TravelVenue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import java.io.File

/**
 * Offline city map. Draws the city's downloaded pack (map + OpenStreetMap
 * places, see [CityMapPacks]) with no internet, plus the verified places of
 * travel_guide.json. Places a Travel guide answer named come in as
 * [EXTRA_HIGHLIGHT] and are drawn as big red pins; tap any dot for its card.
 */
class CityMapActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCityMapBinding
    private lateinit var container: AppContainer
    private var data: TravelGuideData? = null
    private var map: MapLibreMap? = null
    private var city: String = ""
    private var highlight: Set<String> = emptySet()
    private var placesById: Map<String, TravelVenue> = emptyMap()
    /** The current city's download is running (it lives in [CityMapPacks.jobs], not in this screen). */
    private val downloading: Boolean get() = CityMapPacks.jobs.value[CityMapPacks.slug(city)]?.running == true
    /** Working out the framed area's size; replaced whenever the map stops moving. */
    private var sizeJob: kotlinx.coroutines.Job? = null
    /** The framed area's download size in bytes, -1 while unknown. */
    private var areaBytes: Long = -1
    /** Choosing a new area for a city that already has one: the frame over the live map instead of the pack. */
    private var choosingArea = false
    /** The city has its map on the phone and it is the one shown. */
    private val showingPack: Boolean get() = !choosingArea && CityMapPacks.isInstalled(this, city)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapLibre.getInstance(this)
        binding = ActivityCityMapBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets(applyImeInset = false)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        setTitle(R.string.menu_city_map)
        container = AppContainer.get(this)

        val loaded = runCatching { TravelGuideAnswerer.loadData(this) }.getOrNull() ?: run { finish(); return }
        data = loaded
        highlight = intent.getStringArrayExtra(EXTRA_HIGHLIGHT)?.toSet().orEmpty()
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        city = intent.getStringExtra(EXTRA_CITY)?.let { CityCatalog.resolve(this, it, loaded.cities) }
            ?: prefs.getString(PREF_CITY, null)?.let { CityCatalog.resolve(this, it, loaded.cities) }
            ?: loaded.cities.first()

        // Pick one of the guide's cities or type any city with a pack: "Par" -> "Paris, France".
        val field = binding.mapCityInput
        field.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
        field.threshold = 1
        fun fill() = field.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, CityCatalog.choices(this, loaded.cities)))
        fill()
        field.setText(CityCatalog.labelOf(this, city), false)
        fun pick(name: String) {
            city = name
            field.setText(CityCatalog.labelOf(this, name), false)
            field.clearFocus()
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
            prefs.edit().putString(PREF_CITY, city).apply()
            highlight = emptySet()
            choosingArea = false
            binding.mapPlaceCard.visibility = View.GONE
            showCity(fitCamera = true)
            renderJob(CityMapPacks.jobs.value)
        }
        field.setOnItemClickListener { parent, _, position, _ ->
            CityCatalog.resolve(this, parent.getItemAtPosition(position) as String, loaded.cities)?.let { pick(it) }
        }
        field.setOnEditorActionListener { _, _, _ ->
            val name = CityCatalog.resolve(this, field.text.toString(), loaded.cities)
            if (name != null) pick(name) else android.widget.Toast.makeText(this, R.string.travel_city_unknown, android.widget.Toast.LENGTH_SHORT).show()
            true
        }
        lifecycleScope.launch { if (withContext(Dispatchers.IO) { CityCatalog.refresh(applicationContext) }) fill() }
        binding.mapDownloadButton.setOnClickListener { onDownloadButton() }
        binding.mapAreaButton.setOnClickListener {
            // "New area" on a downloaded city: frame another area (it replaces this one); "Cancel": back to the map on the phone.
            choosingArea = !choosingArea
            showCity(fitCamera = !choosingArea)
        }
        // Only the card's first height counts (the frame must not move when the status text changes).
        binding.mapTopCard.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (binding.mapAreaFrame.topInset == 0f) binding.mapAreaFrame.topInset = v.bottom.toFloat()
        }

        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.getMapAsync { m ->
            map = m
            m.uiSettings.isAttributionEnabled = false // our own "© OpenStreetMap contributors" line stays on screen
            m.uiSettings.isLogoEnabled = false
            m.addOnMapClickListener { point -> onMapTap(m, point) }
            m.addOnCameraIdleListener { onCameraIdle() }
            showCity(fitCamera = true)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { CityMapPacks.jobs.collect { renderJob(it) } }
        }
    }

    /** (Re)draws the map for [city]: its pack if downloaded, then its places on top. */
    private fun showCity(fitCamera: Boolean) {
        val m = map ?: return
        val loaded = data ?: return
        val installed = showingPack
        renderStatus(installed)
        val dir = CityMapPacks.dir(this, city)
        val fonts = File(dir, "fonts").takeIf { installed && File(it, CityMapPacks.FONT).isDirectory }
        val world = CityMapWorld.dir(this)
        lifecycleScope.launch {
            // No pack yet: the live world map under the frame, to choose the area from (needs internet).
            val remote = if (installed) null else withContext(Dispatchers.IO) { runCatching { CityMapPacks.world().url }.getOrNull() }
            val styleJson = CityMapStyle.json(
                if (installed) CityMapPacks.mapFile(this@CityMapActivity, city) else null, fonts,
                world = world?.let { File(it, "world.pmtiles") }, worldFonts = world?.let { File(it, "fonts") }, remote = remote,
            )
            val osm = withContext(Dispatchers.IO) {
                runCatching { CityMapPacks.places(this@CityMapActivity, city) }
                    .onFailure { container.appLog.record("MAP", "$city places.json: ${it.message}") }
                    .getOrDefault(emptyList())
            }
            val verified = loaded.venues.filter { it.city.equals(city, ignoreCase = true) }
            placesById = (osm + verified).associateBy { it.id }
            // An answer's place we cannot pin (its card has no coordinates): say so instead of leaving it silently off the map.
            val noPin = verified.filter { it.id in highlight && position(it) == null }.map { it.name }
            if (noPin.isNotEmpty() && !downloading) {
                binding.mapStatus.append("\n" + getString(R.string.map_not_pinned, noPin.joinToString(", ")))
            }
            // Keep the camera on the city: no zooming out to the whole world, no panning far away.
            val box = if (!installed) null else withContext(Dispatchers.IO) { CityMapPacks.bbox(this@CityMapActivity, city) }
            if (box != null) {
                val pad = 0.25
                m.setLatLngBoundsForCameraTarget(LatLngBounds.from(box[3] + pad, box[2] + pad, box[1] - pad, box[0] - pad))
                m.setMinZoomPreference(9.0)
            } else {
                m.setLatLngBoundsForCameraTarget(null)
                m.setMinZoomPreference(0.0)
            }
            m.setStyle(Style.Builder().fromJson(styleJson)) { style -> addPlaces(style, verified, osm, fonts != null) }
            if (fitCamera) fitTo(m, verified, osm)
        }
    }

    /**
     * Where to pin [v]: its card's coordinates, else a map-only position from
     * assets/map_locations.json (the building it is inside), else null. Those
     * extra positions never reach the model; they only place the pin.
     */
    private fun position(v: TravelVenue): Pair<Double, Double>? =
        v.latLon ?: extraLocations[v.id]?.let { it.first to it.second }

    private val extraLocations: Map<String, Triple<Double, Double, String>> by lazy {
        runCatching {
            val o = org.json.JSONObject(assets.open("map_locations.json").bufferedReader().use { it.readText() })
            o.keys().asSequence().filter { !it.startsWith("_") }.associateWith { k ->
                val e = o.getJSONObject(k)
                Triple(e.getDouble("lat"), e.getDouble("lon"), e.optString("inside"))
            }
        }.getOrDefault(emptyMap())
    }

    private fun feature(v: TravelVenue, kind: String): Feature? {
        val (lat, lon) = position(v) ?: return null
        return Feature.fromGeometry(Point.fromLngLat(lon, lat)).apply {
            addStringProperty("id", v.id)
            addStringProperty("name", v.name)
            addStringProperty("kind", kind)
            addStringProperty("category", v.category)
        }
    }

    private fun addPlaces(style: Style, verified: List<TravelVenue>, osm: List<TravelVenue>, labels: Boolean) {
        val verifiedIds = verified.map { it.id }.toSet()
        val features = osm.filter { it.id !in verifiedIds && it.id !in highlight }.mapNotNull { feature(it, "osm") } +
            verified.filter { it.id !in highlight }.mapNotNull { feature(it, "verified") } +
            (osm + verified).filter { it.id in highlight }.distinctBy { it.id }.mapNotNull { feature(it, "answer") }
        style.addSource(GeoJsonSource(SOURCE_PLACES, FeatureCollection.fromFeatures(features)))
        val kind = Expression.get("kind")
        style.addLayer(
            CircleLayer(LAYER_OSM, SOURCE_PLACES).withFilter(Expression.eq(kind, "osm")).withProperties(
                PropertyFactory.circleRadius(Expression.interpolate(Expression.linear(), Expression.zoom(),
                    Expression.stop(10, 2.0), Expression.stop(16, 5.0))),
                PropertyFactory.circleColor(Expression.match(Expression.get("category"), Expression.color(Color.parseColor("#9e9e9e")),
                    Expression.stop("restaurant", Expression.color(Color.parseColor("#e08a3c"))),
                    Expression.stop("cafe", Expression.color(Color.parseColor("#e08a3c"))),
                    Expression.stop("pharmacy", Expression.color(Color.parseColor("#00897b"))),
                    Expression.stop("hospital", Expression.color(Color.parseColor("#455a64"))),
                    Expression.stop("park_playground", Expression.color(Color.parseColor("#4caf50"))),
                    Expression.stop("museum", Expression.color(Color.parseColor("#7e57c2"))))),
                PropertyFactory.circleStrokeColor("#ffffff"),
                PropertyFactory.circleStrokeWidth(1.0f),
            ),
        )
        style.addLayer(
            CircleLayer(LAYER_VERIFIED, SOURCE_PLACES).withFilter(Expression.eq(kind, "verified")).withProperties(
                PropertyFactory.circleRadius(7.0f),
                PropertyFactory.circleColor("#1e6fd9"),
                PropertyFactory.circleStrokeColor("#ffffff"),
                PropertyFactory.circleStrokeWidth(2.0f),
            ),
        )
        style.addLayer(
            CircleLayer(LAYER_ANSWER, SOURCE_PLACES).withFilter(Expression.eq(kind, "answer")).withProperties(
                PropertyFactory.circleRadius(11.0f),
                PropertyFactory.circleColor("#e53935"),
                PropertyFactory.circleStrokeColor("#ffffff"),
                PropertyFactory.circleStrokeWidth(3.0f),
            ),
        )
        if (labels) {
            // Names next to the answer's pins always, and next to the verified places once zoomed in.
            style.addLayer(
                SymbolLayer(LAYER_LABELS, SOURCE_PLACES)
                    .withFilter(Expression.any(Expression.eq(kind, "answer"),
                        Expression.all(Expression.eq(kind, "verified"), Expression.gte(Expression.zoom(), Expression.literal(13.0)))))
                    .withProperties(
                        PropertyFactory.textField(Expression.get("name")),
                        PropertyFactory.textFont(arrayOf(CityMapPacks.FONT)),
                        PropertyFactory.textSize(12f),
                        PropertyFactory.textOffset(arrayOf(0f, 1.3f)),
                        PropertyFactory.textAnchor("top"),
                        PropertyFactory.textColor("#202020"),
                        PropertyFactory.textHaloColor("#ffffff"),
                        PropertyFactory.textHaloWidth(1.5f),
                        PropertyFactory.textOptional(true),
                    ),
            )
        }
    }

    /** The answer's pins when there are any, else the city's verified places, else the whole pack. */
    private fun fitTo(m: MapLibreMap, verified: List<TravelVenue>, osm: List<TravelVenue>) {
        val ok = { p: Pair<Double, Double> -> p.first.isFinite() && p.second.isFinite() && !(p.first == 0.0 && p.second == 0.0) }
        val focus = (osm + verified).filter { it.id in highlight }.mapNotNull { position(it) }.filter(ok)
            .ifEmpty { verified.filter { it.status != "outside_city" }.mapNotNull { position(it) }.filter(ok) }
            .ifEmpty { osm.mapNotNull { position(it) }.filter(ok) }
            .ifEmpty { listOfNotNull(CityCatalog.byName(this, city)?.let { it.lat to it.lon }) }
        when {
            focus.isEmpty() -> Unit
            !showingPack && highlight.isEmpty() -> m.moveCamera(
                CameraUpdateFactory.newLatLngZoom(LatLng(focus.map { it.first }.average(), focus.map { it.second }.average()), AREA_ZOOM),
            )
            focus.size == 1 -> m.cameraPosition = CameraPosition.Builder()
                .target(LatLng(focus[0].first, focus[0].second)).zoom(14.0).build()
            else -> {
                val bounds = LatLngBounds.Builder().apply { focus.forEach { include(LatLng(it.first, it.second)) } }.build()
                m.moveCamera(CameraUpdateFactory.newLatLngBounds(bounds, 120))
                if (m.cameraPosition.zoom > 16) m.moveCamera(CameraUpdateFactory.zoomTo(16.0))
            }
        }
    }

    private fun onMapTap(m: MapLibreMap, point: LatLng): Boolean {
        val screen = m.projection.toScreenLocation(point)
        val pad = 24f * resources.displayMetrics.density
        val box = android.graphics.RectF(screen.x - pad, screen.y - pad, screen.x + pad, screen.y + pad)
        val hit = m.queryRenderedFeatures(box, LAYER_ANSWER, LAYER_VERIFIED, LAYER_OSM).firstOrNull()
        val venue = hit?.getStringProperty("id")?.let { placesById[it] }
        if (venue == null) {
            binding.mapPlaceCard.visibility = View.GONE
            return false
        }
        binding.mapPlaceTitle.text = venue.name
        binding.mapPlaceDetails.text = cardDetails(venue)
        binding.mapPlaceAsk.setOnClickListener {
            startActivity(TravelGuideActivity.askAbout(this, city, venue.id))
        }
        binding.mapPlaceCard.visibility = View.VISIBLE
        return true
    }

    /** The card without its id line and without the fields nobody knows. */
    private fun cardDetails(v: TravelVenue): String {
        // "Status: osm" + "Source: OpenStreetMap, data as of 19 Dec 2026" (older packs: "Source: OpenStreetMap (2026-12-15)") -> one line.
        val osmDate = v.card.lineSequence().firstOrNull { it.startsWith("Source: OpenStreetMap") }
            ?.let { OSM_DATE.find(it)?.groupValues?.get(1) }
        val lines = v.card.lineSequence().drop(1)
            .filterNot { it.endsWith(": UNKNOWN") || it.startsWith("Map: ") || it.startsWith("Not known: ") }
            .filterNot { it == "Status: osm" || (v.status == "osm" && it.startsWith("Source: OpenStreetMap")) }
            .toMutableList()
        if (v.status == "osm") lines += getString(R.string.map_source_osm, osmDate ?: "?")
        return lines.joinToString("\n") +
            (if (v.latLon == null) extraLocations[v.id]?.let { "\n" + getString(R.string.map_inside, it.third) } ?: "" else "")
    }

    private fun renderStatus(installed: Boolean) {
        binding.mapProgress.visibility = if (downloading) View.VISIBLE else View.GONE
        binding.mapDownloadButton.isEnabled = !downloading
        binding.mapAreaFrame.visibility = if (!installed && !downloading) View.VISIBLE else View.GONE
        val hasPack = CityMapPacks.isInstalled(this, city)
        binding.mapAreaButton.visibility = if (hasPack && !downloading) View.VISIBLE else View.GONE
        binding.mapAreaButton.setText(if (choosingArea) R.string.map_area_cancel else R.string.map_area_new)
        if (downloading) return
        if (installed) {
            sizeJob?.cancel()
            val mb = CityMapPacks.sizeOnDisk(this, city) / 1_000_000.0
            val places = runCatching { CityMapPacks.places(this, city).size }.getOrDefault(0)
            binding.mapStatus.text = getString(R.string.map_status_offline, places, mb)
            binding.mapDownloadButton.setText(R.string.map_delete)
        } else {
            binding.mapStatus.setText(R.string.map_area_hint)
            binding.mapDownloadButton.setText(R.string.map_area_download)
            binding.mapDownloadButton.isEnabled = false
            onCameraIdle()
        }
    }

    /** The framed area, west, south, east, north; null before the map is there. */
    private fun framedArea(): List<Double>? {
        val m = map ?: return null
        val f = binding.mapAreaFrame.frame
        // The keyboard open (typing a city) squeezes the screen: a frame a few lines tall is not the area meant.
        val minSide = 120f * resources.displayMetrics.density
        if (f.width() < minSide || f.height() < minSide) return null
        val nw = m.projection.fromScreenLocation(android.graphics.PointF(f.left, f.top))
        val se = m.projection.fromScreenLocation(android.graphics.PointF(f.right, f.bottom))
        return listOf(nw.longitude, se.latitude, se.longitude, nw.latitude)
    }

    /** What an area is called: the chosen city when it is in the frame, else the list's city nearest the frame's middle. */
    private fun areaPlace(bbox: List<Double>): CityCatalog.City? {
        val chosen = CityCatalog.byName(this, city)
        if (chosen != null && chosen.lon in bbox[0]..bbox[2] && chosen.lat in bbox[1]..bbox[3]) return chosen
        return CityCatalog.nearest(this, (bbox[1] + bbox[3]) / 2, (bbox[0] + bbox[2]) / 2)
    }

    /** The map stopped moving: the framed area's size, worked out from the world map's directories. */
    private fun onCameraIdle() {
        if (showingPack || downloading) return
        val bbox = framedArea() ?: return
        // The field says what the area will be called: the chosen city while it is in the frame, else the nearest one.
        areaPlace(bbox)?.let { binding.mapCityInput.setText(it.label, false) }
        sizeJob?.cancel()
        areaBytes = -1
        binding.mapDownloadButton.isEnabled = false
        val (w, h) = CityMapPacks.areaKm(bbox)
        if (maxOf(w, h) > CityMapPacks.AREA_MAX_KM) {
            binding.mapStatus.text = getString(R.string.map_area_too_big, maxOf(w, h), CityMapPacks.AREA_MAX_KM)
            return
        }
        binding.mapStatus.text = getString(R.string.map_area_estimating, w, h)
        sizeJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(500)
            val bytes = withContext(Dispatchers.IO) { runCatching { CityMapPacks.world().plan(bbox).bytes } }
            bytes.onSuccess {
                areaBytes = it
                binding.mapStatus.text = getString(R.string.map_area_size, w, h, maxOf(1.0, it / 1_000_000.0))
                binding.mapDownloadButton.isEnabled = true
            }.onFailure {
                container.appLog.record("MAP", "area size: ${it.javaClass.simpleName}: ${it.message}")
                binding.mapStatus.setText(R.string.map_area_offline)
            }
        }
    }

    private fun onDownloadButton() {
        val target = city
        if (showingPack) {
            CityMapPacks.delete(this, target)
            showCity(fitCamera = true) // back out to the country view: the streets are gone
            return
        }
        val bbox = framedArea() ?: return
        val place = areaPlace(bbox)
        val name = place?.name ?: target
        NetworkPolicy.confirmIfNeeded(this, container.settings) {
            if (!name.equals(city, ignoreCase = true)) {
                city = name
                binding.mapCityInput.setText(CityCatalog.labelOf(this, name), false)
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_CITY, name).apply()
            }
            choosingArea = false
            container.appLog.record("MAP", "$name: downloading area $bbox (about $areaBytes bytes of map), frame ${binding.mapAreaFrame.frame} in ${binding.mapView.width}x${binding.mapView.height}")
            CityMapPacks.startArea(applicationContext, name, place?.country.orEmpty(), bbox) { container.appLog.record("MAP", it) }
            renderJob(CityMapPacks.jobs.value)
        }
    }

    /** Shows the current city's download as it goes; called whenever [CityMapPacks.jobs] changes. */
    private fun renderJob(jobs: Map<String, CityMapPacks.Job>) {
        val job = jobs[CityMapPacks.slug(city)] ?: return
        when {
            job.finished -> {
                if (map == null) return // the map's own first draw will show the new pack
                CityMapPacks.forget(city)
                showCity(fitCamera = true)
            }
            job.error != null -> {
                CityMapPacks.forget(city)
                renderStatus(false)
                binding.mapStatus.text = getString(R.string.map_download_failed, job.error)
            }
            else -> {
                renderStatus(false)
                val mb = job.done / 1_000_000.0
                binding.mapStatus.text = when {
                    job.waiting -> getString(R.string.map_waiting_network, mb)
                    job.phase == CityMapPacks.PHASE_PLACES -> getString(R.string.map_area_places)
                    job.phase == CityMapPacks.PHASE_FONTS -> getString(R.string.map_area_fonts)
                    job.total > 0 -> getString(R.string.map_downloading_of, mb, job.total / 1_000_000.0)
                    else -> getString(R.string.map_downloading, mb)
                }
                if (job.total > 0 && !job.waiting) {
                    binding.mapProgress.isIndeterminate = false
                    binding.mapProgress.setProgressCompat((job.done * 100 / job.total).toInt(), false)
                } else {
                    binding.mapProgress.isIndeterminate = true
                }
            }
        }
    }

    override fun onStart() { super.onStart(); binding.mapView.onStart() }
    override fun onResume() { super.onResume(); binding.mapView.onResume() }
    override fun onPause() { binding.mapView.onPause(); super.onPause() }
    override fun onStop() { binding.mapView.onStop(); super.onStop() }
    override fun onLowMemory() { super.onLowMemory(); binding.mapView.onLowMemory() }
    override fun onDestroy() { binding.mapView.onDestroy(); super.onDestroy() }
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); binding.mapView.onSaveInstanceState(outState) }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        UtilityMenu.inflate(this, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        UtilityMenu.handle(this, item.itemId) || super.onOptionsItemSelected(item)

    companion object {
        const val EXTRA_CITY = "city"
        const val EXTRA_HIGHLIGHT = "highlight_ids"
        private const val PREFS = "city_map"
        private const val PREF_CITY = "city"
        private const val SOURCE_PLACES = "places"
        private const val LAYER_OSM = "places-osm"
        private const val LAYER_VERIFIED = "places-verified"
        private const val LAYER_ANSWER = "places-answer"
        private const val LAYER_LABELS = "places-labels-pins"
        private val OSM_DATE = Regex("""(?:data as of |\()([^)]+?)\)?$""")
        /** Without the city's pack only the app's plain world map is there: show the country around the city, not an empty street-level view. */
        /** Without the city's pack: the frame first covers the city, about 15 km across. */
        private const val AREA_ZOOM = 10.5

        fun intent(context: Context, city: String, highlightIds: Collection<String>): Intent =
            Intent(context, CityMapActivity::class.java)
                .putExtra(EXTRA_CITY, city)
                .putExtra(EXTRA_HIGHLIGHT, highlightIds.toTypedArray())
    }
}
