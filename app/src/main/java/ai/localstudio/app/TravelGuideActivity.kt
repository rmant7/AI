package ai.localstudio.app

import android.content.ActivityNotFoundException
import android.content.Context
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
import ai.localstudio.app.travel.CityCatalog
import ai.localstudio.app.travel.CityMapPacks
import ai.localstudio.app.travel.TravelAnswerText
import ai.localstudio.app.travel.TravelGuideAnswerer
import ai.localstudio.app.travel.TravelGuideData
import ai.localstudio.app.travel.TravelInputCheck
import ai.localstudio.app.travel.TravelRetriever
import ai.localstudio.app.travel.TravelVenue
import ai.localstudio.core.runtime.OperationTimeoutException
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
 * Hugging Face as a custom chat model) -- or, when Gemma 4 E4B and its
 * travel LoRA adapter are downloaded and the adapter is switched on, by
 * Gemma with that adapter (see [AppContainer.travelGuideAnswerSeed]).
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
    private var answerer: TravelGuideAnswerer? = null
    private var city: String? = null
    private var askJob: Job? = null
    /** "Ask about this place" from the map: questions go to this one place's card until the chip is closed. */
    private var pinned: TravelVenue? = null
    private var pinChip: Chip? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTravelGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.travelBuild.text = getString(R.string.travel_build, BuildConfig.CI_RUN, BuildConfig.GIT_SHA)
        binding.root.applySystemBarInsets(applyImeInset = true)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        setTitle(R.string.menu_travel_guide)
        container = AppContainer.get(this)

        val loaded = runCatching { TravelGuideAnswerer.loadData(this) }
            .onFailure { container.appLog.record("TRAVEL", "LOAD FAILED: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
        if (loaded == null) {
            binding.travelAnswer.setText(R.string.travel_load_failed)
            binding.travelAskButton.isEnabled = false
            return
        }
        data = loaded
        answerer = TravelGuideAnswerer(container, loaded)
        retriever = answerer?.retriever

        val prefs = getPreferences(MODE_PRIVATE)
        setupCityField(loaded.cities)
        city = prefs.getString(PREF_CITY, null)?.let { CityCatalog.resolve(this, it, loaded.cities) } ?: loaded.cities.first()
        binding.travelCityInput.setText(city?.let { CityCatalog.labelOf(this, it) }, false)
        city?.let { warm(it) }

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
        // Back during an answer leaves the app with this screen kept, so the answer goes on.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (askJob?.isActive == true) {
                    moveTaskToBack(true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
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

        // Opened from a place on the offline map: that city, that place, asked at once.
        val askCity = intent.getStringExtra(EXTRA_CITY)?.let { CityCatalog.resolve(this, it, loaded.cities) }
        val askId = intent.getStringExtra(EXTRA_PLACE_ID)
        if (askCity != null && askId != null) {
            city = askCity
            binding.travelCityInput.setText(askCity, false)
            val venue = loaded.venues.firstOrNull { it.id == askId }
                ?: runCatching { CityMapPacks.places(this, askCity) }.getOrDefault(emptyList()).firstOrNull { it.id == askId }
            if (venue != null) {
                pin(venue)
                binding.travelQuestionInput.setText(getString(R.string.travel_ask_place_question, venue.name))
                binding.root.post { ask() }
            }
        }
    }

    private fun pin(venue: TravelVenue) {
        unpin()
        pinned = venue
        pinChip = Chip(this).apply {
            text = getString(R.string.travel_asking_about, venue.name)
            setOnClickListener { unpin() }
        }.also { binding.travelExamples.addView(it, 0) }
    }

    private fun unpin() {
        pinned = null
        pinChip?.let { binding.travelExamples.removeView(it) }
        pinChip = null
    }

    /** One place's card as the whole context: the model answers about that place only. */
    /**
     * The city field: pick one of the guide's cities, or type any city that has an offline pack
     * ("Par" -> "Paris, France"). The list grows when a newer catalog comes from the internet.
     */
    private fun setupCityField(verified: List<String>) {
        val field = binding.travelCityInput
        field.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
        field.asCityField()
        fun fill() = field.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, CityCatalog.choices(this, verified)))
        fill()
        field.setOnItemClickListener { parent, _, position, _ ->
            CityCatalog.resolve(this, parent.getItemAtPosition(position) as String, verified)?.let { selectCity(it) }
            hideKeyboard()
        }
        field.setOnEditorActionListener { _, _, _ ->
            val name = CityCatalog.resolve(this, field.text.toString(), verified)
            if (name != null) selectCity(name) else Toast.makeText(this, R.string.travel_city_unknown, Toast.LENGTH_SHORT).show()
            hideKeyboard()
            true
        }
        lifecycleScope.launch { if (withContext(Dispatchers.IO) { CityCatalog.refresh(applicationContext) }) fill() }
    }

    private fun selectCity(name: String) {
        city = name
        warm(name)
        binding.travelCityInput.setText(CityCatalog.labelOf(this, name), false)
        getPreferences(MODE_PRIVATE).edit().putString(PREF_CITY, name).apply()
        unpin()
    }

    /** Builds the city's retriever (map places included) in the background, so Ask does not wait for it. */
    private fun warm(name: String) {
        val answerer = answerer ?: return
        lifecycleScope.launch(Dispatchers.Default) { runCatching { answerer.retrieverFor(name) } }
    }

    private fun askPinned(answerer: TravelGuideAnswerer, venue: TravelVenue, question: String) {
        binding.travelAnswer.text = "…"
        binding.travelPlaces.removeAllViews()
        setBusy(true)
        container.appLog.record("TRAVEL", "${venue.city}: ${question.length} chars, asked about ${venue.id}")
        val retrieved = TravelRetriever.Result(listOf(TravelRetriever.Hit(venue, 0.0)), emptyList())
        val app = applicationContext
        askJob = lifecycleScope.launch {
            GenerationKeepAliveService.begin(app)
            val startedAt = System.currentTimeMillis()
            try {
                val reply = withContext(Dispatchers.IO) {
                    answerer.answer(retrieved, question) { partial ->
                        if (partial.isNotBlank()) runOnUiThread { if (askJob?.isActive == true) binding.travelAnswer.text = partial }
                    } ?: throw IllegalStateException(getString(R.string.travel_model_missing))
                }
                val text = TravelAnswerText.withoutCitations(TravelAnswerText.clean(reply.raw)).ifBlank { getString(R.string.travel_empty_answer) }
                // Whatever the model left out, the card's own facts follow, word for word: nothing made up.
                val facts = placeFacts(venue).filterNot { text.contains(it.substringAfter(": ").trim()) }
                binding.travelAnswer.text = if (facts.isEmpty()) text else text.trimEnd() + "\n\n" + getString(R.string.travel_place_facts) + "\n" + facts.joinToString("\n")
                binding.travelContext.text = reply.contextText
                if (venue.latLon != null) addPlaceButton(venue)
                val ms = System.currentTimeMillis() - startedAt
                container.appLog.record("TRAVEL", "done in $ms ms, ${reply.raw.length} chars back; ${reply.timing}")
                binding.travelModelStatus.text = getString(R.string.travel_answer_timing, ms / 1000.0, reply.timing ?: "")
            } catch (e: OperationTimeoutException) {
                binding.travelAnswer.text = getString(R.string.chat_compare_timeout_error, e.limitMs / 1000)
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                binding.travelAnswer.text = getString(R.string.chat_compare_timeout_error, TravelGuideAnswerer.GENERATION_TIMEOUT_MS / 1000)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                container.appLog.record("TRAVEL", "FAILED: ${e.javaClass.simpleName}: ${e.message}")
                showFailure(e)
            } finally {
                GenerationKeepAliveService.end(app)
                setBusy(false)
            }
        }
    }

    /**
     * A failed answer, said plainly. A model too big for the memory free right now (Roman's phone: Gemma
     * needs ~7.6 GB, ~2.9 GB was free) gets the list of downloaded models to answer with instead, so the
     * person picks one, rather than an error or a smaller model chosen for them.
     */
    private fun showFailure(e: Exception) {
        val text = e.message ?: e.toString()
        if (!text.contains("Insufficient RAM")) {
            binding.travelAnswer.text = getString(R.string.chat_compare_generic_error, text)
            return
        }
        val need = Regex("needs ~([0-9.]+ GB)").find(text)?.groupValues?.get(1) ?: "?"
        val free = Regex("only ~([0-9.]+ GB)").find(text)?.groupValues?.get(1) ?: "?"
        binding.travelAnswer.text = getString(R.string.travel_model_too_big, need, free)
        chooseModel()
    }

    /** The card's known facts (no header, About, unknowns, coordinates or bookkeeping lines). */
    private fun placeFacts(v: TravelVenue): List<String> =
        v.card.lineSequence().drop(1).filterNot {
            it.endsWith(": UNKNOWN") || it.startsWith("About: ") || it.startsWith("Map: ") || it.startsWith("Not known: ") ||
                it.startsWith("Status: ") || it.startsWith("Indoor: ") || it.startsWith("Area: ")
        }.toList()

    override fun onResume() {
        super.onResume()
        // The file can be deleted on the Models screen while this one is stopped.
        renderModelStatus()
        container.travelGuideInFront = true
        warmUp()
    }

    override fun onPause() {
        container.travelGuideInFront = false
        super.onPause()
    }

    /**
     * Loads the model while the user reads the screen and types: on a phone
     * the load is seconds of the first answer's wait otherwise.
     */
    private fun warmUp() {
        val data = data ?: return
        if (askJob?.isActive == true) return
        val answerSeed = container.travelGuideAnswerSeed(data.modelRepo)
        if (answerSeed.isCustom && container.downloads.stateOf(answerSeed) != DownloadState.Installed) return
        lifecycleScope.launch(Dispatchers.IO) {
            container.warmTravelGuide(data.modelRepo, data.systemPrompt)?.takeIf { it > 0 }?.let {
                container.appLog.record("TRAVEL", "model loaded ahead of the question in $it ms")
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_ANSWER_WITH, Menu.NONE, R.string.travel_answer_with)
        UtilityMenu.inflate(this, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == MENU_ANSWER_WITH) { chooseModel(); return true }
        return UtilityMenu.handle(this, item.itemId) || super.onOptionsItemSelected(item)
    }

    /**
     * Any downloaded chat model can answer: the guide hands it the places it found, so a newer, better
     * small model is tried by downloading it on Models, with no training. "Automatic" keeps the old
     * choice (a model with its travel adapter on, else TravelModel).
     */
    private fun chooseModel() {
        val data = data ?: return
        val seeds = container.installedChatSeeds(data.modelRepo)
        val labels = listOf(getString(R.string.travel_answer_with_auto)) + seeds.map { seed ->
            if (container.activeLoraAdapters(seed.id).isNotEmpty()) "${seed.title} + LoRA" else seed.title
        }
        val current = container.settings.travelGuideModelId
        val checked = seeds.indexOfFirst { it.id == current }.let { if (it < 0) 0 else it + 1 }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.travel_answer_with)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                container.settings.travelGuideModelId = if (which == 0) null else seeds[which - 1].id
                container.appLog.record("TRAVEL", "answer with: ${container.settings.travelGuideModelId ?: "automatic"}")
                dialog.dismiss()
                renderModelStatus()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun renderModelStatus() {
        val data = data ?: return
        val answerSeed = container.travelGuideAnswerSeed(data.modelRepo)
        // A base model + its travel adapter (see LoraAdapters.travelGuide) is installed by definition.
        val seed = if (container.isSmallTravelModel(data.modelRepo, answerSeed)) answerSeed else null
        val state = seed?.let { container.downloads.stateOf(it) } ?: DownloadState.Installed
        binding.travelQuestionLayout.hint = getString(if (seed == null) R.string.travel_question_hint_any else R.string.travel_question_hint)
        binding.travelModelStatus.text = when (state) {
            DownloadState.Installed -> getString(
                R.string.travel_model_ready,
                if (seed == null && container.activeLoraAdapters(answerSeed.id).isNotEmpty()) "${answerSeed.title} + LoRA" else answerSeed.title,
            )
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
        val answerer = answerer ?: return
        val typed = binding.travelQuestionInput.text?.toString()?.trim().orEmpty()
        if (typed.isEmpty() || askJob?.isActive == true) return
        GenerationKeepAliveService.askPermissionOnce(this)
        // A question that names another city is about that city (Roman, on Sarajevo, asked in Russian what to visit in Paphos).
        val named = answerer.cities.find(typed)
        if (named != null && named.city != city && pinned == null) {
            container.appLog.record("TRAVEL", "question names ${named.city}, switched from $city")
            selectCity(named.city)
        } else if (named == null && pinned == null) {
            // A city from the catalog ("What to visit in Guernsey?" while on Kaunas): that city, not Kaunas's places.
            CityCatalog.mentioned(this, typed)?.name?.takeIf { !it.equals(city, ignoreCase = true) }?.let { other ->
                container.appLog.record("TRAVEL", "question names $other (catalog), switched from $city")
                selectCity(other)
            }
        }
        val city = city ?: return
        // A city from the catalog is answered from its offline pack's places: no pack, nothing to answer from.
        if (city !in data.cities && !CityMapPacks.isInstalled(this, city)) {
            binding.travelPlaces.removeAllViews()
            binding.travelAnswer.text = getString(R.string.travel_city_needs_map, CityCatalog.labelOf(this, city))
            binding.travelPlaces.addView(
                MaterialButton(this).apply {
                    setText(R.string.travel_city_open_map)
                    isAllCaps = false
                    setOnClickListener { startActivity(CityMapActivity.intent(this@TravelGuideActivity, city, emptyList())) }
                },
            )
            return
        }
        // "Kansas" read as Kaunas: the model gets "Kaunas", or it answers that it knows nothing about Kansas.
        val question = if (named != null && named.city == city && named.exact) answerer.cities.normalize(typed, named) else typed
        // The map's places are read and indexed off the main thread: on Roman's and the tester's phones it took
        // up to 19 s and Android showed "isn't responding" (550).
        hideKeyboard()
        binding.travelAskButton.isEnabled = false
        askJob = lifecycleScope.launch {
            val retriever = withContext(Dispatchers.Default) { answerer.retrieverFor(city) }
            binding.travelAskButton.isEnabled = true
            askWith(answerer, retriever, city, question, data)
        }
    }

    private fun askWith(answerer: TravelGuideAnswerer, retriever: TravelRetriever, city: String, question: String, data: TravelGuideData) {
        val answerSeed = container.travelGuideAnswerSeed(data.modelRepo)
        if (answerSeed.isCustom && container.downloads.stateOf(answerSeed) != DownloadState.Installed) {
            Toast.makeText(this, R.string.travel_model_missing, Toast.LENGTH_LONG).show()
            return
        }
        hideKeyboard()
        pinned?.let { askPinned(answerer, it, question); return }

        binding.travelPlaces.removeAllViews()
        // Gemma + its travel adapter reads any language and anything, so only greetings get the fixed note.
        val fullModel = !container.isSmallTravelModel(data.modelRepo, answerSeed)
        if (fullModel) {
            if (answerer.inputCheck.check(question) == TravelInputCheck.Verdict.GREETING) {
                binding.travelAnswer.text = getString(R.string.travel_greeting, city)
            } else {
                askFullModel(answerer, retriever, city, question, data)
            }
            return
        }
        val note = when (answerer.inputCheck.check(question)) {
            TravelInputCheck.Verdict.GREETING -> getString(R.string.travel_greeting, city)
            TravelInputCheck.Verdict.NOT_ENGLISH -> getString(R.string.travel_not_english, city)
            TravelInputCheck.Verdict.UNCLEAR -> getString(R.string.travel_unclear, city)
            TravelInputCheck.Verdict.OK -> null
        }
        if (note != null) {
            container.appLog.record("TRAVEL", "$city: no question to answer, fixed note")
            binding.travelAnswer.text = note
            return
        }
        retriever.offTopic(question, city)?.let { topic ->
            container.appLog.record("TRAVEL", "$city: off-topic question ($topic), fixed note")
            binding.travelAnswer.text = getString(R.string.travel_off_topic, city, topic)
            return
        }
        val retrieved = retriever.forPrompt(question, city)
        binding.travelAnswer.text = "…"
        binding.travelPlaces.removeAllViews()
        setBusy(true)
        // Ids and sizes only, never the question itself (see AppLog: the log is meant to be shareable).
        container.appLog.record("TRAVEL", "$city: ${question.length} chars, cards ${retrieved.venues.map { it.venue.id }}")

        val app = applicationContext
        askJob = lifecycleScope.launch {
            GenerationKeepAliveService.begin(app)
            val startedAt = System.currentTimeMillis()
            try {
                val reply = withContext(Dispatchers.IO) {
                    answerer.answer(retrieved, question) { partial ->
                        // Shown as it is written: on a phone the first words come long before the last.
                        if (partial.isNotBlank()) runOnUiThread { if (askJob?.isActive == true) binding.travelAnswer.text = partial }
                    } ?: throw IllegalStateException(getString(R.string.travel_model_missing))
                }
                showAnswer(TravelAnswerText.clean(reply.raw), reply.contextText, data)
                val ms = System.currentTimeMillis() - startedAt
                container.appLog.record("TRAVEL", "done in $ms ms, ${reply.raw.length} chars back, context ${reply.contextText.length} chars; ${reply.timing}")
                // Where the seconds went, on screen: the numbers that decide what to speed up next.
                binding.travelModelStatus.text = getString(R.string.travel_answer_timing, ms / 1000.0, reply.timing ?: "")
            } catch (e: OperationTimeoutException) {
                binding.travelAnswer.text = getString(R.string.chat_compare_timeout_error, e.limitMs / 1000)
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                binding.travelAnswer.text = getString(R.string.chat_compare_timeout_error, TravelGuideAnswerer.GENERATION_TIMEOUT_MS / 1000)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                container.appLog.record("TRAVEL", "FAILED: ${e.javaClass.simpleName}: ${e.message}")
                showFailure(e)
            } finally {
                GenerationKeepAliveService.end(app)
                setBusy(false)
            }
        }
    }

    /**
     * With the full model: route first (any language; places or not), then
     * either a general answer or the usual venue search on the English
     * version of the question, answered in the question's own language.
     */
    private fun askFullModel(answerer: TravelGuideAnswerer, retriever: TravelRetriever, city: String, question: String, data: TravelGuideData) {
        binding.travelAnswer.text = "…"
        setBusy(true)
        val app = applicationContext
        askJob = lifecycleScope.launch {
            GenerationKeepAliveService.begin(app)
            val startedAt = System.currentTimeMillis()
            val onPartial: (String) -> Unit = { partial ->
                if (partial.isNotBlank()) runOnUiThread { if (askJob?.isActive == true) binding.travelAnswer.text = partial }
            }
            try {
                val route = withContext(Dispatchers.IO) { answerer.route(question, city) }
                    ?: TravelGuideAnswerer.Route.Places(question)
                val reply = when (route) {
                    TravelGuideAnswerer.Route.General -> {
                        container.appLog.record("TRAVEL", "$city: ${question.length} chars, general question")
                        withContext(Dispatchers.IO) { answerer.answerGeneral(question, onPartial) }
                    }
                    is TravelGuideAnswerer.Route.Places -> {
                        val topic = retriever.offTopic(route.englishQuery, city)
                        if (topic != null) {
                            container.appLog.record("TRAVEL", "$city: off-topic question ($topic), fixed note")
                            binding.travelAnswer.text = getString(R.string.travel_off_topic, city, topic)
                            return@launch
                        }
                        val retrieved = retriever.forPrompt(route.englishQuery, city)
                        container.appLog.record("TRAVEL", "$city: ${question.length} chars, cards ${retrieved.venues.map { it.venue.id }}")
                        withContext(Dispatchers.IO) { answerer.answer(retrieved, question, onPartial = onPartial) }
                    }
                } ?: throw IllegalStateException(getString(R.string.travel_model_missing))
                showAnswer(TravelAnswerText.clean(reply.raw), reply.contextText, data)
                val ms = System.currentTimeMillis() - startedAt
                container.appLog.record("TRAVEL", "done in $ms ms, ${reply.raw.length} chars back, context ${reply.contextText.length} chars; ${reply.timing}")
                binding.travelModelStatus.text = getString(R.string.travel_answer_timing, ms / 1000.0, reply.timing ?: "")
            } catch (e: OperationTimeoutException) {
                binding.travelAnswer.text = getString(R.string.chat_compare_timeout_error, e.limitMs / 1000)
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                binding.travelAnswer.text = getString(R.string.chat_compare_timeout_error, TravelGuideAnswerer.GENERATION_TIMEOUT_MS / 1000)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                container.appLog.record("TRAVEL", "FAILED: ${e.javaClass.simpleName}: ${e.message}")
                showFailure(e)
            } finally {
                GenerationKeepAliveService.end(app)
                setBusy(false)
            }
        }
    }

    private fun showAnswer(answer: String, contextText: String, data: TravelGuideData) {
        binding.travelAnswer.text = TravelAnswerText.withoutCitations(answer).ifBlank { getString(R.string.travel_empty_answer) }
        val mapPlaces = city?.let { c -> runCatching { CityMapPacks.places(this, c) }.getOrNull() }.orEmpty()
        val byId = mapPlaces.associateBy { it.id } + data.venues.associateBy { it.id }
        val cited = TravelAnswerText.citedIds(answer).mapNotNull { byId[it] }.distinctBy { it.id }
        if (cited.size > 1) {
            binding.travelPlaces.addView(
                MaterialButton(this).apply {
                    setText(R.string.travel_show_all_on_map)
                    isAllCaps = false
                    setOnClickListener { startActivity(CityMapActivity.intent(this@TravelGuideActivity, cited.first().city, cited.map { it.id })) }
                },
            )
        }
        cited.forEach { addPlaceButton(it) }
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

    /** The app's own offline map, the place as a red pin; the phone's maps app only when it has no coordinates. */
    private fun openMap(venue: TravelVenue) {
        if (venue.latLon != null) {
            startActivity(CityMapActivity.intent(this, venue.city, listOf(venue.id)))
            return
        }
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
        // The answer ended while the user was away (Back during an answer leaves the app): tell them.
        if (!busy && binding.travelProgress.visibility == View.VISIBLE &&
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        ) {
            GenerationKeepAliveService.answerReady(this)
        }
        binding.travelAskButton.isEnabled = !busy
        binding.travelProgress.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    companion object {
        private const val MENU_ANSWER_WITH = 9301
        private const val PREF_CITY = "travel_city"
        private const val EXTRA_CITY = "ask_city"
        private const val EXTRA_PLACE_ID = "ask_place_id"

        /** Opens the guide asking about one place (a verified one or one from the city's OpenStreetMap pack). */
        fun askAbout(context: Context, city: String, placeId: String): Intent =
            Intent(context, TravelGuideActivity::class.java).putExtra(EXTRA_CITY, city).putExtra(EXTRA_PLACE_ID, placeId)
    }
}
