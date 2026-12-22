package ai.localstudio.app

import ai.localstudio.app.travel.CityCatalog
import ai.localstudio.app.travel.CityMapPacks
import ai.localstudio.app.travel.TravelGuideAnswerer
import android.os.Bundle
import android.text.format.Formatter
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Every city map in one list, like Google Maps' offline maps (Roman asked
 * for it: before, a map could only be deleted from its own city's map
 * screen). Each downloaded map shows its size and data date, whether a newer
 * one is online, and Open, Update and Delete; the others show Download.
 */
class OfflineMapsActivity : AppCompatActivity() {

    private val container by lazy { AppContainer.get(this) }
    private lateinit var list: LinearLayout
    private var cities: List<String> = emptyList()
    /** City -> the pack's version online; absent while not asked yet or with no internet. */
    private val online = HashMap<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val pad = (12 * resources.displayMetrics.density).toInt()
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        // The insets on the scrolling view, not the list: the list keeps its margins, and the cards no longer
        // scroll under the status bar.
        setContentView(ScrollView(this).apply { addView(list); applySystemBarInsets() })

        // The guide's cities, then every other city whose pack is on the phone (picked from the catalog).
        val verified = runCatching { TravelGuideAnswerer.loadData(this).cities }.getOrDefault(emptyList())
        // Every map on the phone, by its folder: the areas downloaded from the map too (Roman saw only the five).
        val verifiedSlugs = verified.map { CityMapPacks.slug(it) }.toSet()
        cities = verified + CityMapPacks.installedAreas(this).filter { CityMapPacks.slug(it) !in verifiedSlugs }
        render()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CityMapPacks.jobs.collect { jobs ->
                    jobs.values.filter { it.finished }.forEach { CityMapPacks.forget(it.city) }
                    render()
                }
            }
        }
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                cities.filter { CityMapPacks.isInstalled(this@OfflineMapsActivity, it) }
                    .mapNotNull { c -> CityMapPacks.onlineVersion(c)?.let { c to it } }
            }
            online.putAll(found)
            render()
        }
    }

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply {
            setText(R.string.offline_maps_intro)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        })
        val jobs = CityMapPacks.jobs.value
        val installed = cities.filter { CityMapPacks.isInstalled(this, it) }
        val total = installed.sumOf { CityMapPacks.sizeOnDisk(this, it) }
        if (installed.isNotEmpty()) {
            list.addView(TextView(this).apply {
                text = getString(R.string.offline_maps_total, installed.size, Formatter.formatShortFileSize(this@OfflineMapsActivity, total))
                setPadding(0, dp(8), 0, 0)
            })
        }
        (installed + (cities - installed.toSet())).forEach { city -> list.addView(row(city, jobs[CityMapPacks.slug(city)])) }
    }

    private fun row(city: String, job: CityMapPacks.Job?): View {
        val installed = CityMapPacks.isInstalled(this, city)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(TextView(this).apply {
            text = city
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
        })
        val status = when {
            job?.running == true && job.waiting -> getString(R.string.map_waiting_network, job.done / 1e6)
            job?.running == true -> if (job.total > 0) {
                getString(R.string.map_downloading_of, job.done / 1e6, job.total / 1e6)
            } else {
                getString(R.string.map_downloading, job.done / 1e6)
            }
            job?.error != null -> getString(R.string.map_download_failed, job.error)
            installed -> {
                val size = Formatter.formatShortFileSize(this, CityMapPacks.sizeOnDisk(this, city))
                val date = CityMapPacks.builtDate(this, city)?.let(::prettyDate) ?: getString(R.string.offline_maps_date_unknown)
                val mine = CityMapPacks.installedVersion(this, city)
                val newest = online[city]
                val update = when {
                    newest == null -> ""
                    mine == newest -> "\n" + getString(R.string.offline_maps_up_to_date)
                    else -> "\n" + getString(R.string.offline_maps_update_available)
                }
                getString(R.string.offline_maps_installed, size, date) + update
            }
            else -> getString(R.string.offline_maps_not_downloaded)
        }
        box.addView(TextView(this).apply { text = status; setPadding(0, dp(4), 0, dp(4)) })

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun button(label: Int, outlined: Boolean, onClick: () -> Unit) {
            val style = if (outlined) com.google.android.material.R.attr.materialButtonOutlinedStyle else com.google.android.material.R.attr.materialButtonStyle
            buttons.addView(MaterialButton(this, null, style).apply {
                setText(label)
                isAllCaps = false
                isEnabled = job?.running != true
                setOnClickListener { onClick() }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
            })
        }
        if (installed) {
            button(R.string.offline_maps_open, outlined = true) {
                startActivity(CityMapActivity.intent(this, city, emptyList()))
            }
            button(R.string.offline_maps_update, outlined = true) { download(city) }
            button(R.string.offline_maps_delete, outlined = true) { confirmDelete(city) }
        } else {
            button(R.string.map_download, outlined = false) { download(city) }
        }
        box.addView(buttons)
        return MaterialCardView(this).apply {
            addView(box)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
    }

    private fun download(city: String) {
        NetworkPolicy.confirmIfNeeded(this, container.settings) {
            container.appLog.record("MAP", "$city: downloading pack (offline maps page)")
            CityMapPacks.start(this, city) { container.appLog.record("MAP", it) }
            render()
        }
    }

    private fun confirmDelete(city: String) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.offline_maps_delete_confirm, city, Formatter.formatShortFileSize(this, CityMapPacks.sizeOnDisk(this, city))))
            .setPositiveButton(R.string.offline_maps_delete) { _, _ ->
                CityMapPacks.delete(this, city)
                container.appLog.record("MAP", "$city: pack deleted (offline maps page)")
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** "2026-12-19" -> "19 Dec 2026". */
    private fun prettyDate(iso: String): String = runCatching {
        val d = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse(iso)!!
        SimpleDateFormat("d MMM yyyy", Locale.ENGLISH).format(d)
    }.getOrDefault(iso)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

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
}
