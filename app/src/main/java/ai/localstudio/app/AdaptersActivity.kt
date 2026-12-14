package ai.localstudio.app

import android.os.Bundle
import android.text.format.Formatter
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ai.localstudio.app.databinding.ActivityAdaptersBinding
import ai.localstudio.app.databinding.ItemLoraAdapterBinding
import ai.localstudio.app.models.LocalModels
import ai.localstudio.app.models.LoraAdapterSeed
import ai.localstudio.app.models.LoraAdapters
import ai.localstudio.app.models.LoraDownloadState
import kotlinx.coroutines.launch

/**
 * LoRA adapters: small files that change how a base model answers, applied
 * on top of it when it loads (see [LoraAdapters]). Each one is downloaded,
 * switched on or off and given a strength here; the base model itself is
 * downloaded and chosen on the Models screen as usual.
 */
class AdaptersActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAdaptersBinding
    private lateinit var container: AppContainer
    private val rows = mutableMapOf<String, ItemLoraAdapterBinding>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAdaptersBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        setTitle(R.string.menu_adapters)
        container = AppContainer.get(this)

        LoraAdapters.SEEDS.forEach { seed ->
            val row = ItemLoraAdapterBinding.inflate(layoutInflater, binding.adaptersList, true)
            rows[seed.id] = row
            row.adapterTitle.text = seed.title
            row.adapterDescription.text = seed.description
            row.adapterEnabled.setOnCheckedChangeListener { button, checked ->
                if (!button.isPressed) return@setOnCheckedChangeListener
                val enabled = container.settings.enabledLoraIds
                container.settings.enabledLoraIds = if (checked) enabled + seed.id else enabled - seed.id
                container.onLoraAdaptersChanged("${seed.id} ${if (checked) "on" else "off"}")
                render(seed, container.loraDownloads.states.value[seed.id])
            }
            row.adapterStrength.addOnChangeListener { _, value, fromUser ->
                row.adapterStrengthLabel.text = getString(R.string.adapters_strength, (value * 100).toInt())
                if (fromUser) container.settings.setLoraScale(seed.id, value)
            }
            row.adapterStrength.addOnSliderTouchListener(object : com.google.android.material.slider.Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) = Unit
                override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                    container.onLoraAdaptersChanged("${seed.id} strength ${slider.value}")
                }
            })
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.loraDownloads.states.collect { states ->
                    LoraAdapters.SEEDS.forEach { render(it, states[it.id]) }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The base model may have been downloaded or deleted on the Models screen meanwhile.
        LoraAdapters.SEEDS.forEach { render(it, container.loraDownloads.states.value[it.id]) }
    }

    private fun render(seed: LoraAdapterSeed, state: LoraDownloadState?) {
        val row = rows[seed.id] ?: return
        val store = container.loraStore
        val installed = store.isInstalled(seed)
        val bases = LocalModels.SEEDS.filter { it.id in seed.baseSeedIds }
        val baseInstalled = bases.any { container.modelStore.isInstalled(it) }
        row.adapterBase.text = getString(
            if (baseInstalled) R.string.adapters_base_ready else R.string.adapters_base_missing,
            bases.joinToString { it.title }.ifEmpty { seed.baseSeedIds.joinToString() },
        )
        val size = Formatter.formatShortFileSize(this, if (installed) store.fileFor(seed).length() else seed.approxSizeBytes)
        row.adapterProgress.visibility = if (state is LoraDownloadState.Running) View.VISIBLE else View.GONE
        when {
            state is LoraDownloadState.Running -> {
                val p = state.progress
                row.adapterStatus.text = getString(
                    R.string.adapters_downloading,
                    Formatter.formatShortFileSize(this, p.bytesDownloaded),
                    Formatter.formatShortFileSize(this, p.bytesTotal),
                )
                row.adapterProgress.isIndeterminate = p.bytesTotal <= 0
                row.adapterProgress.setProgressCompat((p.fraction * 100).toInt(), true)
                row.adapterAction.setText(R.string.adapters_cancel)
                row.adapterAction.setOnClickListener { container.loraDownloads.cancel(seed) }
            }
            installed -> {
                row.adapterStatus.text = getString(R.string.adapters_installed, size)
                row.adapterAction.setText(R.string.adapters_delete)
                row.adapterAction.setOnClickListener {
                    store.delete(seed)
                    container.onLoraAdaptersChanged("deleted ${seed.id}")
                    render(seed, null)
                }
            }
            else -> {
                row.adapterStatus.text = if (state is LoraDownloadState.Failed) {
                    getString(R.string.adapters_failed, state.message)
                } else {
                    getString(R.string.adapters_not_downloaded, size)
                }
                row.adapterAction.setText(R.string.model_download)
                row.adapterAction.setOnClickListener {
                    container.loraDownloads.clearFailure(seed)
                    container.loraDownloads.start(seed)
                }
            }
        }
        val enabled = seed.id in container.settings.enabledLoraIds
        row.adapterEnabled.isChecked = enabled
        row.adapterEnabled.isEnabled = installed
        row.adapterStrength.isEnabled = installed && enabled
        row.adapterStrength.value = snap(container.settings.loraScale(seed.id, seed.defaultScale))
        row.adapterStrengthLabel.text = getString(R.string.adapters_strength, (row.adapterStrength.value * 100).toInt())
    }

    /** Slider values must sit on its 0.05 steps within 0..1.5, or Slider throws. */
    private fun snap(value: Float): Float = (Math.round(value.coerceIn(0f, 1.5f) * 20) / 20f)

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        UtilityMenu.inflate(this, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        UtilityMenu.handle(this, item.itemId) || super.onOptionsItemSelected(item)
}
