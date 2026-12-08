package ai.localstudio.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import ai.localstudio.app.databinding.ActivityTravelGuideBinding
import ai.localstudio.app.llama.GenerationKeepAliveService
import ai.localstudio.app.models.DownloadState
import ai.localstudio.app.travel.TravelAnswerText
import ai.localstudio.app.travel.TravelGuideData
import ai.localstudio.app.travel.TravelRetriever
import ai.localstudio.app.travel.TravelVenue
import ai.localstudio.core.engine.UserRequest
import ai.localstudio.core.runtime.OperationTimeoutException
import ai.localstudio.core.runtime.withOperationTimeout
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Offline family travel guide for five cities (Colombo, Kaunas, Paphos,
 * Pristina, Sarajevo): children's attractions from a bundled, verified data
 * set (assets/travel_guide.json), answered by a small model fine-tuned on
 * that data (TravelModel, Qwen3.5-0.8B, ~510 MB, downloaded once from
 * Hugging Face as a custom chat model).
 *
 * Each question goes the way the model was trained: [TravelRetriever]
 * picks the venue cards for the chosen city, and the model gets
 * "Context: <cards> / Question: <question>" under its own fine-tuning
 * system prompt — no chat history, no memory, no user persona. The answer
 * cites venue ids in [brackets]; they are turned into map buttons instead
 * of being shown as text.
 */
class TravelGuideActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTravelGuideBinding
    private lateinit var container: AppContainer
    private var data: TravelGuideData? = null
    private var retriever: TravelRetriever? = null
    private var city: String? = null
    private var askJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTravelGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets(applyImeInset = true)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        setTitle(R.string.menu_travel_guide)
        container = AppContainer.get(this)

        val loaded = runCatching { load(this) }
            .onFailure { container.appLog.record("TRAVEL", "LOAD FAILED: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
        if (loaded == null) {
            binding.travelAnswer.setText(R.string.travel_load_failed)
            binding.travelAskButton.isEnabled = false
            return
        }
        data = loaded
        retriever = TravelRetriever(loaded)

        val prefs = getPreferences(MODE_PRIVATE)
        binding.travelCityInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, loaded.cities))
        city = prefs.getString(PREF_CITY, null)?.takeIf { it in loaded.cities } ?: loaded.cities.first()
        binding.travelCityInput.setText(city, false)
        binding.travelCityInput.setOnItemClickListener { parent, _, position, _ ->
            city = parent.getItemAtPosition(position) as String
            prefs.edit().putString(PREF_CITY, city).apply()
        }

        resources.getStringArray(R.array.travel_examples).forEach { example ->
            binding.travelExamples.addView(
                Chip(this).apply {
                    text = example
                    setOnClickListener {
                        binding.travelQuestionInput.setText(example)
                        ask()
                    }
                },
            )
        }

        binding.travelAskButton.setOnClickListener { ask() }
        binding.travelQuestionInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { ask(); true } else false
        }
        binding.travelDownloadButton.setOnClickListener {
            NetworkPolicy.confirmIfNeeded(this, container.settings) { container.startTravelGuideDownload(loaded.modelRepo) }
        }
        binding.travelContextToggle.setOnClickListener {
            val show = binding.travelContext.visibility != View.VISIBLE
            binding.travelContext.visibility = if (show) View.VISIBLE else View.GONE
            binding.travelContextToggle.setText(if (show) R.string.travel_hide_context else R.string.travel_show_context)
        }

        lifecycleScope.launch { container.downloads.state.collect { renderModelStatus() } }
    }

    override fun onResume() {
        super.onResume()
        // The file can be deleted on the Models screen while this one is stopped.
        renderModelStatus()
    }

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

    private fun renderModelStatus() {
        val data = data ?: return
        val seed = container.travelGuideSeed(data.modelRepo)
        val state = container.downloads.stateOf(seed)
        binding.travelModelStatus.text = when (state) {
            DownloadState.Installed -> getString(R.string.travel_model_ready, seed.title)
            is DownloadState.Running -> getString(R.string.travel_model_downloading, (state.progress.fraction * 100).toInt())
            is DownloadState.Resolving -> getString(R.string.travel_model_downloading, 0)
            is DownloadState.Failed -> if (looksOffline(state.message)) {
                getString(R.string.travel_model_offline)
            } else {
                getString(R.string.travel_model_failed, state.message)
            }
            is DownloadState.Paused, DownloadState.Idle -> getString(R.string.travel_model_missing)
        }
        binding.travelDownloadButton.visibility = when (state) {
            is DownloadState.Paused, is DownloadState.Failed, DownloadState.Idle -> View.VISIBLE
            else -> View.GONE
        }
    }

    /** A real phone report: "Unable to resolve host huggingface.co" with Wi-Fi off. Say that plainly. */
    private fun looksOffline(message: String): Boolean =
        listOf("resolve host", "UnknownHost", "No address associated", "Network is unreachable", "failed to connect", "timeout")
            .any { message.contains(it, ignoreCase = true) }

    private fun ask() {
        val data = data ?: return
        val retriever = retriever ?: return
        val city = city ?: return
        val question = binding.travelQuestionInput.text?.toString()?.trim().orEmpty()
        if (question.isEmpty() || askJob?.isActive == true) return
        if (container.downloads.stateOf(container.travelGuideSeed(data.modelRepo)) != DownloadState.Installed) {
            Toast.makeText(this, R.string.travel_model_missing, Toast.LENGTH_LONG).show()
            return
        }
        hideKeyboard()

        val retrieved = retriever.retrieveSmart(question, city)
        binding.travelAnswer.text = "…"
        binding.travelPlaces.removeAllViews()
        setBusy(true)
        // Ids and sizes only, never the question itself (see AppLog: the log is meant to be shareable).
        container.appLog.record("TRAVEL", "$city: ${question.length} chars, cards ${retrieved.venues.map { it.venue.id }}")

        val app = applicationContext
        askJob = lifecycleScope.launch {
            GenerationKeepAliveService.begin(app)
            try {
                val (answer, contextText) = withContext(Dispatchers.IO) {
                    val source = container.travelGuideSource(data.modelRepo, data.systemPrompt)
                        ?: throw IllegalStateException(getString(R.string.travel_model_missing))
                    val contextText = fitContext(retrieved, question, source.contextTokens)
                    val reply = container.heavyOperations.track {
                        withOperationTimeout(GENERATION_TIMEOUT_MS, GENERATION_DEADLINE_MS) {
                            source.orchestrator.handle(
                                UserRequest(
                                    conversationId = "travel-" + System.currentTimeMillis(),
                                    text = "Context:\n$contextText\n\nQuestion: $question",
                                    memoryEnabled = false,
                                ),
                            )
                        }
                    }
                    reply.text to contextText
                }
                showAnswer(TravelAnswerText.clean(answer), contextText, data)
                container.appLog.record("TRAVEL", "done, ${answer.length} chars back")
            } catch (e: OperationTimeoutException) {
                binding.travelAnswer.text = getString(R.string.chat_compare_timeout_error, e.limitMs / 1000)
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                binding.travelAnswer.text = getString(R.string.chat_compare_timeout_error, GENERATION_TIMEOUT_MS / 1000)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                container.appLog.record("TRAVEL", "FAILED: ${e.javaClass.simpleName}: ${e.message}")
                binding.travelAnswer.text = getString(R.string.chat_compare_generic_error, e.message ?: e.toString())
            } finally {
                GenerationKeepAliveService.end(app)
                setBusy(false)
            }
        }
    }

    /**
     * The retrieved cards, dropping from the end until the prompt fits the
     * context engine's budget (75% of the window, ~4 chars a token): a user
     * message over budget would be dropped whole, leaving the model nothing.
     */
    private fun fitContext(result: TravelRetriever.Result, question: String, contextTokens: Int): String {
        val maxChars = ((contextTokens * 0.75).toInt() - 150) * 4 - question.length - 40
        var trimmed = result
        while (trimmed.venues.size > 1 && trimmed.formatContext().length > maxChars) {
            trimmed = trimmed.copy(venues = trimmed.venues.dropLast(1))
        }
        return trimmed.formatContext()
    }

    private fun showAnswer(answer: String, contextText: String, data: TravelGuideData) {
        binding.travelAnswer.text = TravelAnswerText.withoutCitations(answer).ifBlank { getString(R.string.travel_empty_answer) }
        val byId = data.venues.associateBy { it.id }
        TravelAnswerText.citedIds(answer).mapNotNull { byId[it] }.forEach { addPlaceButton(it) }
        binding.travelContext.text = contextText
        binding.travelContextToggle.visibility = View.VISIBLE
    }

    private fun addPlaceButton(venue: TravelVenue) {
        val button = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.travel_open_map, venue.name)
            isAllCaps = false
            setOnClickListener { openMap(venue) }
        }
        binding.travelPlaces.addView(button)
    }

    private fun openMap(venue: TravelVenue) {
        val name = Uri.encode(venue.name)
        val uri = venue.latLon?.let { (lat, lon) -> Uri.parse("geo:$lat,$lon?q=$lat,$lon($name)") }
            ?: Uri.parse("geo:0,0?q=$name, ${Uri.encode(venue.city)}")
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.travel_no_maps_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setBusy(busy: Boolean) {
        binding.travelAskButton.isEnabled = !busy
        binding.travelProgress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private companion object {
        const val PREF_CITY = "travel_city"
        const val GENERATION_TIMEOUT_MS = 120_000L
        const val GENERATION_DEADLINE_MS = 300_000L

        @Volatile
        var cached: TravelGuideData? = null

        fun load(activity: AppCompatActivity): TravelGuideData = cached ?: TravelGuideData.parse(
            activity.assets.open(TravelGuideData.ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() },
        ).also { cached = it }
    }
}
