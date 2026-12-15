package ai.localstudio.app.travel

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The map's look, as a MapLibre style. Reads a pack's map.pmtiles (Protomaps
 * basemap schema: earth, water, landuse, roads, buildings, places, ...) straight
 * from the phone's storage, so nothing is fetched while it draws. Kept small on
 * purpose: land, water, parks, roads, buildings, street and district names.
 * With no pack yet it is a plain background, and the places still show as dots.
 */
object CityMapStyle {

    const val ATTRIBUTION = "© OpenStreetMap contributors"

    fun json(map: File?, fontsDir: File?): String {
        val style = JSONObject()
            .put("version", 8)
            .put("sources", JSONObject())
            .put("layers", JSONArray())
        val layers = style.getJSONArray("layers")
        layers.put(JSONObject().put("id", "background").put("type", "background")
            .put("paint", JSONObject().put("background-color", if (map == null) "#e8eef2" else "#cfe3ef")))
        if (map == null) return style.toString()

        if (fontsDir != null) style.put("glyphs", "file://${fontsDir.absolutePath}/{fontstack}/{range}.pbf")
        style.getJSONObject("sources").put(
            SOURCE,
            JSONObject().put("type", "vector").put("url", "pmtiles://file://${map.absolutePath}").put("attribution", ATTRIBUTION),
        )
        fill(layers, "earth", "earth", "#f4f1ea")
        fill(layers, "landuse-park", "landuse", "#cfe8c4", kinds("park", "grass", "garden", "forest", "wood", "nature_reserve", "golf_course", "playground", "zoo", "cemetery"))
        fill(layers, "landuse-urban", "landuse", "#ece7df", kinds("hospital", "school", "university", "college", "industrial", "military"))
        fill(layers, "landuse-beach", "landuse", "#f6ebc4", kinds("beach", "sand"))
        fill(layers, "water", "water", "#a9cfe6")
        fill(layers, "buildings", "buildings", "#e2ddd4", minZoom = 14.0)
        line(layers, "roads-path", "roads", "#ffffff", 0.8, kinds("path", "other"), minZoom = 14.0, dash = true)
        line(layers, "roads-minor", "roads", "#ffffff", 1.6, kinds("minor_road"), minZoom = 12.0)
        line(layers, "roads-major", "roads", "#fff3c6", 2.6, kinds("major_road"))
        line(layers, "roads-highway", "roads", "#ffd98a", 3.4, kinds("highway"))
        line(layers, "boundaries", "boundaries", "#a39bb8", 1.0, null)
        if (fontsDir != null) {
            label(layers, "roads-labels", "roads", "line", 11.0, "#5c5c5c", minZoom = 14.0, filter = kinds("major_road", "minor_road", "highway"))
            label(layers, "water-labels", "water", "point", 12.0, "#3c6f92", minZoom = 12.0)
            label(layers, "places-labels", "places", "point", 14.0, "#333333", minZoom = 0.0, filter = null)
        }
        return style.toString()
    }

    private const val SOURCE = "osm"

    private fun kinds(vararg k: String): JSONArray = JSONArray().put("in").put(JSONArray().put("get").put("kind"))
        .put(JSONArray().put("literal").put(JSONArray(k.toList())))

    private fun fill(layers: JSONArray, id: String, layer: String, color: String, filter: JSONArray? = null, minZoom: Double = 0.0) {
        val o = JSONObject().put("id", id).put("type", "fill").put("source", SOURCE).put("source-layer", layer)
            .put("minzoom", minZoom).put("paint", JSONObject().put("fill-color", color))
        if (filter != null) o.put("filter", filter)
        layers.put(o)
    }

    private fun line(layers: JSONArray, id: String, layer: String, color: String, width: Double, filter: JSONArray?, minZoom: Double = 0.0, dash: Boolean = false) {
        val paint = JSONObject().put("line-color", color).put(
            "line-width",
            JSONArray("""["interpolate",["exponential",1.6],["zoom"],10,${width * 0.4},16,${width * 3}]"""),
        )
        if (dash) paint.put("line-dasharray", JSONArray("[2,2]"))
        val o = JSONObject().put("id", id).put("type", "line").put("source", SOURCE).put("source-layer", layer)
            .put("minzoom", minZoom).put("paint", paint)
            .put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
        if (filter != null) o.put("filter", filter)
        layers.put(o)
    }

    private fun label(layers: JSONArray, id: String, layer: String, placement: String, size: Double, color: String, minZoom: Double, filter: JSONArray? = null) {
        val o = JSONObject().put("id", id).put("type", "symbol").put("source", SOURCE).put("source-layer", layer)
            .put("minzoom", minZoom)
            .put("layout", JSONObject()
                .put("symbol-placement", placement)
                .put("text-field", JSONArray("""["coalesce",["get","name:en"],["get","name"]]"""))
                .put("text-font", JSONArray().put(CityMapPacks.FONT))
                .put("text-size", size))
            .put("paint", JSONObject().put("text-color", color).put("text-halo-color", "#ffffff").put("text-halo-width", 1.2))
        if (filter != null) o.put("filter", filter)
        layers.put(o)
    }
}
