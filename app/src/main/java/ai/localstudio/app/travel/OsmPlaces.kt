package ai.localstudio.app.travel

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * An area's named places from OpenStreetMap (Overpass), as the guide's venue cards: the
 * phone's copy of scripts/osm_city_pack.py, so a downloaded area gets the same cards a
 * ready-made city pack has. Only what OpenStreetMap has goes on a card; the rest says UNKNOWN.
 */
object OsmPlaces {

    private val SERVERS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    )

    private class Kind(val category: String, val label: String, val words: String, val indoor: Boolean)

    // Same table as osm_city_pack.py: categories reuse the verified data's names, so "museums / parks / animals" find these too.
    private val KINDS = linkedMapOf(
        ("tourism" to "museum") to Kind("museum", "Museum", "museum exhibition history", true),
        ("tourism" to "gallery") to Kind("museum", "Art gallery", "gallery art exhibition", true),
        ("tourism" to "zoo") to Kind("zoo", "Zoo", "zoo animals", false),
        ("tourism" to "aquarium") to Kind("aquarium", "Aquarium", "aquarium fish animals", true),
        ("tourism" to "theme_park") to Kind("theme_park", "Theme park", "rides amusement", false),
        ("tourism" to "attraction") to Kind("other", "Tourist attraction", "sightseeing attraction", false),
        ("tourism" to "viewpoint") to Kind("beach_open_space", "Viewpoint", "view outdoor", false),
        ("leisure" to "park") to Kind("park_playground", "Park", "park green picnic outdoor", false),
        ("leisure" to "playground") to Kind("park_playground", "Playground", "playground kids outdoor", false),
        ("leisure" to "water_park") to Kind("water_park", "Water park", "water park swimming slides", false),
        ("leisure" to "amusement_arcade") to Kind("entertainment_centre", "Amusement arcade", "games arcade", true),
        ("leisure" to "trampoline_park") to Kind("indoor_play", "Trampoline park", "trampoline play", true),
        ("leisure" to "indoor_play") to Kind("indoor_play", "Indoor playground", "indoor play kids", true),
        ("leisure" to "beach_resort") to Kind("beach_open_space", "Beach", "beach swimming", false),
        ("natural" to "beach") to Kind("beach_open_space", "Beach", "beach swimming", false),
        ("amenity" to "planetarium") to Kind("planetarium", "Planetarium", "planetarium space stars", true),
        ("amenity" to "theatre") to Kind("theatre", "Theatre", "theatre show", true),
        ("amenity" to "cinema") to Kind("theatre", "Cinema", "cinema movies film", true),
        ("amenity" to "restaurant") to Kind("restaurant", "Restaurant", "restaurant food eat dinner lunch", true),
        ("amenity" to "cafe") to Kind("cafe", "Cafe", "cafe coffee food", true),
        ("amenity" to "fast_food") to Kind("restaurant", "Fast food", "fast food eat", true),
        ("amenity" to "ice_cream") to Kind("cafe", "Ice cream shop", "ice cream dessert", true),
        ("amenity" to "pharmacy") to Kind("pharmacy", "Pharmacy", "pharmacy medicine chemist drugstore", true),
        ("amenity" to "hospital") to Kind("hospital", "Hospital", "hospital doctor emergency", true),
        ("amenity" to "clinic") to Kind("hospital", "Clinic", "clinic doctor", true),
        ("shop" to "mall") to Kind("mall_with_kids_zone", "Shopping mall", "mall shopping", true),
        ("shop" to "toys") to Kind("other", "Toy shop", "toys shop", true),
    )
    private val WORSHIP = Kind("temple_cultural", "Place of worship", "temple church mosque cultural", true)

    private fun yesNo(v: String) = v
    private fun list(v: String) = v.replace(";", ", ").replace("_", " ")
    private fun wikipedia(v: String): String {
        val lang = v.substringBefore(":", "")
        val title = v.substringAfter(":", "")
        if (lang.isEmpty() || title.isEmpty()) return v
        return "https://$lang.wikipedia.org/wiki/" + URLEncoder.encode(title.replace(" ", "_"), "UTF-8").replace("+", "%20")
    }

    private val EXTRA: List<Triple<String, String, (String) -> String>> = listOf(
        Triple("cuisine", "Cuisine", ::list), Triple("diet:vegetarian", "Vegetarian", ::yesNo), Triple("diet:vegan", "Vegan", ::yesNo),
        Triple("diet:halal", "Halal", ::yesNo), Triple("diet:gluten_free", "Gluten free", ::yesNo), Triple("outdoor_seating", "Outdoor seating", ::yesNo),
        Triple("takeaway", "Takeaway", ::yesNo), Triple("delivery", "Delivery", ::yesNo), Triple("reservation", "Reservations", ::yesNo),
        Triple("highchair", "High chairs", ::yesNo), Triple("kids_area", "Kids area", ::yesNo), Triple("changing_table", "Baby changing table", ::yesNo),
        Triple("toilets", "Toilets", ::yesNo), Triple("toilets:wheelchair", "Wheelchair toilet", ::yesNo), Triple("wheelchair", "Wheelchair access", ::yesNo),
        Triple("air_conditioning", "Air conditioning", ::yesNo), Triple("internet_access", "Internet", ::list), Triple("smoking", "Smoking", ::yesNo),
        Triple("payment:cards", "Cards accepted", ::yesNo), Triple("payment:credit_cards", "Credit cards", ::yesNo), Triple("payment:cash", "Cash", ::yesNo),
        Triple("drive_through", "Drive-through", ::yesNo), Triple("dispensing", "Dispenses prescriptions", ::yesNo),
        Triple("emergency", "Emergency department", ::yesNo), Triple("healthcare:speciality", "Speciality", ::list),
        Triple("religion", "Religion", ::list), Triple("denomination", "Denomination", ::list), Triple("museum", "Museum type", ::list),
        Triple("attraction", "Attraction type", ::list), Triple("sport", "Sport", ::list), Triple("leisure", "Leisure type", ::list),
        Triple("theatre:genre", "Theatre genre", ::list), Triple("operator", "Run by", { it }), Triple("brand", "Brand", { it }),
        Triple("start_date", "Since", { it }), Triple("heritage", "Heritage listed", { "yes" }), Triple("architect", "Architect", { it }),
        Triple("building:architecture", "Architecture", ::list), Triple("level", "Floor", { it }), Triple("capacity", "Capacity", { it }),
        Triple("alt_name", "Also called", ::list), Triple("old_name", "Old name", ::list), Triple("email", "Email", { it }),
        Triple("contact:email", "Email", { it }), Triple("contact:facebook", "Facebook", { it }), Triple("contact:instagram", "Instagram", { it }),
        Triple("wikipedia", "Wikipedia", ::wikipedia), Triple("wikidata", "Wikidata", { "https://www.wikidata.org/wiki/$it" }),
    )

    fun query(bbox: List<Double>): String {
        val (w, s, e, n) = bbox
        val box = "($s,$w,$n,$e)"
        val parts = KINDS.keys.joinToString("") { (k, v) -> "nwr[\"$k\"=\"$v\"][\"name\"]$box;" } +
            "nwr[\"amenity\"=\"place_of_worship\"][\"name\"][\"tourism\"]$box;"
        return "[out:json][timeout:180];($parts);out center tags;"
    }

    /** Asks Overpass, trying the next server when one is busy (blocking). */
    fun fetch(bbox: List<Double>): JSONObject {
        val body = "data=" + URLEncoder.encode(query(bbox), "UTF-8")
        var last: Exception? = null
        for (attempt in 0 until 6) {
            val conn = URL(SERVERS[attempt % SERVERS.size]).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 30_000
                conn.readTimeout = 240_000
                conn.setRequestProperty("User-Agent", "LocalAiStudio/0.1 (Android)")
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.outputStream.use { it.write(body.toByteArray()) }
                if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
                return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            } catch (e: Exception) {
                last = e
                Thread.sleep(5_000L * (attempt + 1))
            } finally {
                conn.disconnect()
            }
        }
        throw IllegalStateException("the OpenStreetMap server is busy, please try again later (${last?.message})")
    }

    private fun first(tags: JSONObject, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { k -> tags.optString(k, "").trim().ifEmpty { null } }

    private fun kindOf(tags: JSONObject): Kind? {
        for ((kv, kind) in KINDS) if (tags.optString(kv.first) == kv.second) return kind
        return if (tags.optString("amenity") == "place_of_worship") WORSHIP else null
    }

    /** The venue cards of an Overpass answer, for an area called [city] in [country]. */
    fun venues(data: JSONObject, city: String, country: String, today: LocalDate = LocalDate.now()): List<TravelVenue> {
        val built = today.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH))
        val slug = CityMapPacks.slug(city)
        val seen = HashSet<Pair<String, String>>()
        val out = ArrayList<TravelVenue>()
        val elements = data.optJSONArray("elements") ?: return out
        for (i in 0 until elements.length()) {
            val el = elements.getJSONObject(i)
            val tags = el.optJSONObject("tags") ?: continue
            val kind = kindOf(tags) ?: continue
            val name = first(tags, "name:en", "name") ?: continue
            val center = el.optJSONObject("center")
            val lat = if (el.has("lat")) el.getDouble("lat") else center?.optDouble("lat") ?: continue
            val lon = if (el.has("lon")) el.getDouble("lon") else center?.optDouble("lon") ?: continue
            if (!seen.add(name.lowercase() to kind.category)) continue // the same park mapped as a node and an area
            val id = "$slug/osm-${el.getString("type").first()}${el.getLong("id")}"
            val street = listOfNotNull(first(tags, "addr:street"), first(tags, "addr:housenumber")).joinToString(" ")
            val town = listOfNotNull(first(tags, "addr:postcode"), first(tags, "addr:city")).joinToString(" ")
            val address = listOf(street, town).filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { null } ?: first(tags, "addr:full")
            val area = first(tags, "addr:suburb", "addr:district", "addr:city") ?: city
            val about = first(tags, "description:en", "description") ?: run {
                val extra = listOfNotNull(first(tags, "cuisine")?.let { "cuisine: " + list(it) }, first(tags, "religion"))
                "${kind.label} in $city" + (if (extra.isNotEmpty()) " (${extra.joinToString("; ")})" else "") + "."
            }
            val fee = tags.optString("fee")
            val prices = if (fee == "no") "Free" else first(tags, "charge") ?: if (fee == "yes") "Paid entry (amount not listed)" else null
            val hours = first(tags, "opening_hours")
            val phone = first(tags, "phone", "contact:phone", "contact:mobile")
            val web = first(tags, "website", "contact:website", "url")
            val unknown = listOf("opening_hours" to hours, "prices" to prices, "phone" to phone, "website" to web, "address" to address)
                .filter { it.second == null }.map { it.first }
            val lines = mutableListOf(
                "[$id] $name | category: ${kind.category} | ${if (country.isEmpty()) city else "$city, $country"}",
                "About: $about",
                "Address: ${address ?: "UNKNOWN"}",
                "Area: $area",
                "Opening hours: ${hours ?: "UNKNOWN"}",
                "Prices: ${prices ?: "UNKNOWN"}",
                "Ages: UNKNOWN",
                "Indoor: ${if (kind.indoor) "yes" else "no"}",
                "Phone: ${phone ?: "UNKNOWN"}",
                "Website: ${web ?: "UNKNOWN"}",
                "Map: ${"%.5f".format(Locale.ROOT, lat)},${"%.5f".format(Locale.ROOT, lon)}",
            )
            val shown = HashSet<String>()
            for ((tag, title, fmt) in EXTRA) {
                val v = first(tags, tag) ?: continue
                if (title in shown || (tag == "cuisine" && "cuisine:" in about)) continue
                shown += title
                lines += "$title: ${fmt(v)}"
            }
            lines += "Status: osm"
            lines += "Source: OpenStreetMap, data as of $built"
            if (unknown.isNotEmpty()) lines += "Not known: " + unknown.joinToString(", ")
            val aliases = tags.keys().asSequence().filter { it.startsWith("name:") }.map { tags.optString(it) }.filter { it != name }.joinToString(" ")
            val extras = kind.words + " " + tags.optString("cuisine").replace(";", " ").replace("_", " ")
            val tok = { t: String -> TravelRetriever.tokenize(t) }
            out += TravelVenue(
                id = id, city = city, category = kind.category, indoor = kind.indoor, free = prices == "Free",
                status = TravelRetriever.OSM, description = about, card = lines.joinToString("\n"),
                fields = listOf(tok(name), tok(aliases), tok(kind.category.replace('_', ' ')), tok(area), tok(about), tok(extras)),
            )
        }
        return out.sortedBy { it.id }
    }
}
