package io.github.atrejoe.travelguide.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import android.support.v4.media.session.MediaSessionCompat
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import io.github.atrejoe.travelguide.GuideStatus
import io.github.atrejoe.travelguide.R
import io.github.atrejoe.travelguide.MapPlace
import io.github.atrejoe.travelguide.StoryItem
import io.github.atrejoe.travelguide.UpcomingItem
import io.github.atrejoe.travelguide.app
import io.github.atrejoe.travelguide.core.enhance.ClaudeModel
import io.github.atrejoe.travelguide.core.enhance.ClaudeStoryEnhancer
import io.github.atrejoe.travelguide.core.enhance.EnhanceOutcome
import io.github.atrejoe.travelguide.core.enhance.LocalModels
import io.github.atrejoe.travelguide.core.enhance.LocalStoryEnhancer
import io.github.atrejoe.travelguide.core.enhance.StoryEnhancement
import io.github.atrejoe.travelguide.core.geo.GeoMath
import io.github.atrejoe.travelguide.core.geo.GeoPoint
import io.github.atrejoe.travelguide.core.geo.LocationFix
import io.github.atrejoe.travelguide.core.guide.GuideEngine
import io.github.atrejoe.travelguide.core.guide.ToldStory
import io.github.atrejoe.travelguide.core.lang.CountryLanguages
import io.github.atrejoe.travelguide.core.lang.DayPart
import io.github.atrejoe.travelguide.core.lang.MultilingualPoiSource
import io.github.atrejoe.travelguide.core.lang.StoryLanguages
import io.github.atrejoe.travelguide.core.lang.Wait
import io.github.atrejoe.travelguide.core.nav.NominatimClient
import io.github.atrejoe.travelguide.core.nav.OsrmClient
import io.github.atrejoe.travelguide.core.nav.TowardRouter
import io.github.atrejoe.travelguide.core.places.OsmPlaceSource
import io.github.atrejoe.travelguide.core.places.PlaceSource
import io.github.atrejoe.travelguide.core.places.TownLookup
import io.github.atrejoe.travelguide.core.rail.OverpassClient
import io.github.atrejoe.travelguide.core.road.RoadSource
import io.github.atrejoe.travelguide.core.route.PathSource
import io.github.atrejoe.travelguide.core.story.Narration
import io.github.atrejoe.travelguide.core.story.PhrasePicker
import io.github.atrejoe.travelguide.core.story.Poi
import io.github.atrejoe.travelguide.core.story.SentenceSplitter
import io.github.atrejoe.travelguide.core.wiki.WikidataClient
import io.github.atrejoe.travelguide.core.wiki.WikipediaClient
import io.github.atrejoe.travelguide.nav.NavigationState
import io.github.atrejoe.travelguide.nav.RouteRepository
import io.github.atrejoe.travelguide.net.UrlConnectionFetcher
import io.github.atrejoe.travelguide.settings.AppLanguage
import io.github.atrejoe.travelguide.settings.AppSettings
import io.github.atrejoe.travelguide.ui.whereLabel
import io.github.atrejoe.travelguide.settings.Storyteller
import io.github.atrejoe.travelguide.story.LlamaModel
import io.github.atrejoe.travelguide.story.LocalOnDevice
import io.github.atrejoe.travelguide.story.MlKitTranslator
import io.github.atrejoe.travelguide.story.NanoStoryEnhancer
import io.github.atrejoe.travelguide.voice.AudioStream
import io.github.atrejoe.travelguide.voice.GreetingCache
import io.github.atrejoe.travelguide.voice.Narrator
import io.github.atrejoe.travelguide.voice.Narrators
import io.github.atrejoe.travelguide.voice.RenderedSpeech
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.time.LocalTime

/**
 * Runs the guide in the foreground: follows the location, picks stories and narrates them, and
 * exposes pause/resume through the notification, the media session and the Quick Settings tile.
 *
 * All guide logic runs on the main thread; network and synthesis hop to background dispatchers.
 */
class GuideService : LifecycleService(), AudioFocus.Listener {
    // Screens and notifications in the app's language (issue #92).
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }


    private lateinit var engine: GuideEngine
    /** Shared with Android Auto, which can start the guide while it is off (issue #94). */
    private val session: MediaSessionCompat get() = GuideMedia.session(this)
    private lateinit var focus: AudioFocus
    private var narrator: Narrator? = null
    /** Why the narrator isn't the voice picked, when it isn't. */
    private var narratorWarning: String? = null
    /** The narrator's [Narrator.notice] last shown. */
    private var shownNotice: String? = null
    /** Set when voice settings or installed voices change; the narrator is rebuilt between sentences. */
    private var narratorDirty = true
    private var settings = AppSettings()
    private var guideJob: Job? = null

    private var userPaused = false
    private var focusPaused = false
    private var abortStory = false

    /** Greeted the listener since the guide started (issue #82). */
    private var greeted = false

    /** Greetings for the next start, rendered by the chosen voice during an earlier trip. */
    private val greetings by lazy { GreetingCache(File(filesDir, "greetings")) }

    /** Rendered this trip's greetings for the next start (see [prepareNextGreetings]). */
    private var nextGreetingsPrepared = false

    /** What the guide says while the listener waits, varied (issue #82). */
    private val phrases = PhrasePicker()

    /** A story the user asked to hear again; played before anything else, then the guide goes on. */
    private var replayRequest: StoryItem? = null

    /** Wakes the guide loop early, e.g. for a replay while no story is being told. */
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var lastGpsFix = 0L

    private val locationListener = LocationListener { location -> onLocation(location) }

    private val fetcher = UrlConnectionFetcher()
    private val overpass = OverpassClient(fetcher)
    private val nominatim = NominatimClient(fetcher)

    /** One client per Wikipedia: the story language's, and others for places it lacks (issue #71). */
    private val wikipedias = HashMap<String, WikipediaClient>()

    private fun wikipedia(lang: String) = wikipedias.getOrPut(lang) { WikipediaClient(fetcher, lang = lang) }

    private val translator = MlKitTranslator()

    /** The language of the country we are in, looked up again after moving [COUNTRY_RECHECK_M]. */
    private var localLanguage: Pair<GeoPoint, String?>? = null

    private suspend fun localLanguage(point: GeoPoint): String? {
        val last = localLanguage
        if (last != null && GeoMath.distance(last.first, point) < COUNTRY_RECHECK_M) return last.second
        val lang = try {
            CountryLanguages.of(nominatim.country(point))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Try again a little further on; until then, keep what we knew.
            return last?.second
        }
        localLanguage = point to lang
        return lang
    }

    /** The other Wikipedias to search: English and the local language's, unless switched off. */
    private suspend fun fallbackWikipedias(point: GeoPoint): List<WikipediaClient> {
        if (!settings.translatePlaces) return emptyList()
        return listOfNotNull("en", localLanguage(point)).distinct().filter { it != sources.lang }.map(::wikipedia)
    }

    /** Wikipedia and Wikidata in the story language (issue #68). */
    private inner class Sources(val lang: String) {
        val wikipedia = wikipedia(lang)
        val places = MultilingualPoiSource(wikipedia) { point -> fallbackWikipedias(point) }
        private val wikidata = WikidataClient(fetcher, lang = lang)
        val buildings = OsmPlaceSource(overpass, wikidata, lang = lang)
        val towns = TownLookup(nominatim, wikidata, wikipedia, lang = lang)
    }

    private var sources = Sources(AppSettings().language)

    override fun onCreate() {
        super.onCreate()
        // The sources are looked up on every call, so a change of language takes effect at once.
        engine = GuideEngine(
            { center, radius -> sources.places.nearby(center, radius) },
            // From the Wikipedia the place was found in.
            articles = { poi -> wikipedia(poi.lang).article(poi) },
            rails = overpass,
            // Road networks can be large: parse them off the main thread.
            roads = RoadSource { center, major, minor, cycleways ->
                withContext(Dispatchers.Default) { overpass.roads(center, major, minor, cycleways) }
            },
            toward = TowardRouter(nominatim, OsrmClient(fetcher)),
            // Buildings in an old town centre make a sizeable answer: parse it off the main thread.
            places = PlaceSource { center, radius -> withContext(Dispatchers.Default) { sources.buildings.places(center, radius) } },
            towns = { point -> sources.towns.town(point) },
            // Not told again on a later trip (issue #84).
            history = app.storyHistory,
        )
        engine.onActivity = { what -> GuideStatus.update { it.copy(activity = what) } }
        engine.texts = ResourceGuideTexts(this)
        engine.translator = translator
        focus = AudioFocus(this, this)
        GuideNotification.createChannel(this)
        // The car follows the guide through this session; create it before anything is told.
        GuideMedia.session(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val action = intent?.action
        if (action != ACTION_START && guideJob == null) {
            // A stale notification or tile action while the guide is off.
            stopSelf()
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_START -> {
                startGuide()
                // Started from the car to hear a story again (issue #94).
                intent.getLongExtra(EXTRA_STORY, 0L).takeIf { it > 0 && guideJob != null }?.let { requestReplay(it) }
            }
            ACTION_PAUSE -> setUserPaused(true)
            ACTION_RESUME -> setUserPaused(false)
            ACTION_TOGGLE -> setUserPaused(!userPaused)
            ACTION_STOP -> stopGuide()
            ACTION_REPLAY -> requestReplay(intent.getLongExtra(EXTRA_STORY, 0L))
        }
        return START_NOT_STICKY
    }

    private fun startGuide() {
        val types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        if (guideJob != null) return
        GuideStatus.update { it.copy(running = true, paused = false, pauseReason = null, message = getString(R.string.waiting_location)) }
        try {
            ServiceCompat.startForeground(this, GuideNotification.ID, GuideNotification.build(this, GuideStatus.state.value, session), types)
        } catch (e: RuntimeException) {
            // Missing location permission or not allowed to start from the background.
            Log.e(TAG, "Cannot start in the foreground", e)
            GuideStatus.update { it.copy(running = false, message = getString(R.string.could_not_start, e.message.orEmpty())) }
            stopSelf()
            return
        }

        startLocationUpdates()
        guideJob = lifecycleScope.launch {
            launch { watchSettings() }
            // Follow a route shared from a navigation app or imported from a file, when there is one.
            launch {
                RouteRepository.load(this@GuideService)
                RouteRepository.route.collect { route ->
                    engine.extrapolator.plannedRoute = route?.points
                    publishUpcoming(System.currentTimeMillis())
                }
            }
            // Follow a navigation app live through its turn-by-turn notifications (when allowed).
            launch {
                NavigationState.status.collect { status ->
                    val now = System.currentTimeMillis()
                    engine.onNavigation(status?.maneuver, status?.receivedAtMillis?.takeIf { it > 0 } ?: now)
                    publishUpcoming(now)
                }
            }
            // In the car (Android Auto) the guide looks further along the way ahead.
            launch {
                CarStoryOffer.inCar.collect { inCar ->
                    engine.inCar = inCar
                    publishUpcoming(System.currentTimeMillis())
                }
            }
            // Pick up a neural voice once its download finishes.
            launch { app.voiceModels.installed.collect { narratorDirty = true } }
            launch {
                GuideStatus.state
                    .map { listOf(it.current?.title, it.paused, it.pauseReason, it.speaking, it.message) }
                    .distinctUntilChanged()
                    .collect { refreshNotification() }
            }
            runGuide()
        }
        GuideTileService.requestUpdate(this)
    }

    private fun stopGuide() {
        guideJob?.cancel()
        guideJob = null
        greeted = false
        nextGreetingsPrepared = false
        narrator?.release()
        narrator = null
        closeEnhancement()
        replayRequest = null
        focus.abandon()
        stopLocationUpdates()
        engine.reset()
        GuideStatus.update {
            it.copy(
                running = false, paused = false, speaking = false, replaying = null, pauseReason = null, message = null,
                activity = null, waiting = null,
                upcoming = emptyList(), route = emptyList(), routeSource = PathSource.NONE,
            )
        }
        GuideTileService.requestUpdate(this)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (guideJob != null) stopGuide()
        translator.close()
        super.onDestroy()
    }

    private suspend fun watchSettings() {
        app.settings.settings.distinctUntilChanged().collect { s ->
            if (s.language != sources.lang) {
                // Places and stories found so far are in the old language.
                sources = Sources(s.language)
                engine.forgetPlaces()
                narratorDirty = true
            }
            if (s.voiceId != settings.voiceId || s.language != settings.language ||
                s.elevenLabsModel != settings.elevenLabsModel || s.elevenLabsVoiceName != settings.elevenLabsVoiceName
            ) {
                narratorDirty = true
            } else if (s.pitch != settings.pitch || s.rate != settings.rate) {
                narrator?.adjust(s.pitch, s.rate)
            }
            settings = s
            GuideStatus.update { it.copy(storyteller = storytellerName()?.let { name -> getString(R.string.stories_retold_by, name) } ?: getString(R.string.stories_builtin)) }
            engine.motion.modeOverride = s.modeOverride
            engine.walkingPlaces = s.walkingPlaces
            // Always set: places found in another Wikipedia must be told in this language, or not at all.
            engine.language = StoryLanguages.of(s.language)
            engine.translator = translator.takeIf { s.translatePlaces }
        }
    }

    /** The narrator to use for the next sentence; never swapped while one is speaking. */
    private suspend fun currentNarrator(): Narrator {
        val existing = narrator
        if (existing != null && !narratorDirty) return existing
        existing?.drain()
        existing?.release()
        narratorDirty = false
        val choice = doing(getString(R.string.loading_the_voice)) { Narrators.create(this, settings, app.voiceModels) }
        narratorWarning = choice.warning
        shownNotice = null
        GuideStatus.update { it.copy(voiceLabel = choice.narrator.label, voiceWarning = choice.warning) }
        // Rendered now, so they can play at once while the listener waits (issue #82).
        val language = StoryLanguages.of(settings.language)
        choice.narrator.prepareAside(Wait.entries.flatMap { language.patience(it) })
        return choice.narrator.also { narrator = it }
    }

    /**
     * Says hello when the guide starts, a little differently each time (issue #82), in the chosen
     * voice. An on-device voice takes seconds to load, so the greeting it rendered during an
     * earlier trip plays at once meanwhile (issue #90); without one, the guide waits for the voice.
     */
    private suspend fun greet(): Unit = coroutineScope {
        greeted = true
        val loading = async { currentNarrator() }
        val language = StoryLanguages.of(settings.language)
        val dayPart = DayPart.of(LocalTime.now().hour)
        val kept = greetings.load(greetingKey(), dayPart)
        if (focus.request()) {
            try {
                if (kept != null) {
                    val (text, speech) = kept
                    rememberGreeting(text)
                    playKept(speech)
                } else {
                    val narrator = loading.await()
                    val greeting = pickGreeting(language.greetings(dayPart), avoid = lastGreeting())
                    rememberGreeting(greeting)
                    val pieces = Narrators.pieces(narrator, SentenceSplitter.split(greeting, language))
                    narrator.prepare(pieces.map { it.text })
                    for (piece in pieces) {
                        if (!narrator.speak(piece.text)) break
                    }
                    narrator.drain()
                }
            } finally {
                focus.abandon()
            }
        }
        loading.await()
        Unit
    }

    /** Plays a greeting rendered earlier, at the pitch chosen now. */
    private suspend fun playKept(speech: RenderedSpeech) {
        val stream = AudioStream("greeting").also { it.pitch = settings.pitch }
        try {
            if (stream.write(speech.samples, speech.sampleRate)) stream.drain()
        } finally {
            stream.release()
        }
    }

    /** The chosen voice, rate and language: a kept greeting only plays for the same ones. */
    private fun greetingKey() = "${settings.voiceId}|${settings.rate}|${settings.language}"

    private fun lastGreeting(): String? = getSharedPreferences(PREFS, MODE_PRIVATE).getString(LAST_GREETING, null)

    private fun rememberGreeting(text: String) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(LAST_GREETING, text).apply()
    }

    private fun pickGreeting(options: List<String>, avoid: String?): String =
        options.filter { it != avoid }.ifEmpty { options }.random()

    /**
     * Renders the greetings for the next start, one per part of the day, in the chosen voice, and
     * keeps them ([GreetingCache]). Done once per trip, after the first story, while the guide
     * waits for the next one. Only for the voice picked: not for one that reads in its place.
     */
    private suspend fun prepareNextGreetings() {
        if (nextGreetingsPrepared) return
        nextGreetingsPrepared = true
        val narrator = narrator ?: return
        if (narratorWarning != null || !narrator.rendersOnDevice) return
        val key = greetingKey()
        val language = StoryLanguages.of(settings.language)
        val just = lastGreeting()
        for (dayPart in DayPart.entries) {
            val text = pickGreeting(language.greetings(dayPart), avoid = just)
            val speech = narrator.render(text) ?: return
            withContext(Dispatchers.IO) { greetings.store(key, dayPart, text, speech) }
        }
    }

    /**
     * Runs [block]; when it keeps the listener waiting, says up to [times] times that the guide is
     * still at it (issue #82), with words the voice has ready, so they don't add to the wait.
     */
    private suspend fun <T> reassuring(wait: Wait, times: Int, block: suspend () -> T): T = coroutineScope {
        val reassurance = launch {
            delay(PATIENCE_AFTER_MILLIS)
            repeat(times) { i ->
                if (i > 0) delay(PATIENCE_AGAIN_MILLIS)
                val narrator = narrator ?: return@launch
                if (isPaused()) return@launch
                val ready = StoryLanguages.of(settings.language).patience(wait).filter(narrator::isPrepared)
                if (ready.isEmpty() || !focus.request()) return@launch
                narrator.speak(phrases.pick("patience:$wait", ready))
            }
        }
        try {
            block()
        } finally {
            reassurance.cancel()
        }
    }

    private suspend fun runGuide() {
        // Sound right away, before the first location fix and the first search (issue #90), in the
        // language and voice chosen: the settings may not have reached watchSettings yet.
        settings = app.settings.current()
        greet()
        while (true) {
            withTimeoutOrNull(TICK_MILLIS) { wake.receive() }
            if (isPaused()) continue
            val story = replayRequest
            if (story != null) {
                replayRequest = null
                replay(story)
                continue
            }
            // Load (or reload) the voice ahead of the first story so problems show up early.
            if (narratorDirty) currentNarrator()
            val now = System.currentTimeMillis()
            try {
                if (engine.refreshIfNeeded(now)) {
                    GuideStatus.update { it.copy(knownPlaces = engine.knownPlaces, message = null) }
                }
            } catch (e: IOException) {
                Log.w(TAG, "Could not fetch places", e)
                GuideStatus.update { it.copy(message = getString(R.string.wikipedia_unreachable)) }
                continue
            }
            publishUpcoming(now)
            val narration = engine.nextNarration(now)
            if (narration == null) {
                GuideStatus.update { it.copy(waiting = engine.waitingFor(now)) }
                // Between stories: fetch what the next one needs, so it starts without delay.
                engine.prefetchArticles()
                continue
            }
            publishUpcoming(now)
            val told = retold(narration)
            tell(told.narration, told.by)
            engine.onNarrationFinished(System.currentTimeMillis())
        }
    }

    private var enhancement: StoryEnhancement? = null
    private var enhancementConfig: List<Any>? = null

    /** A story ready to tell, and who told it, as shown with the story (issue #90). */
    private data class Told(val narration: Narration, val by: String)

    /** The storyteller chosen in the settings, by name. */
    private fun storytellerName(): String? = when (settings.storyteller) {
        Storyteller.BUILT_IN -> null
        Storyteller.GEMINI_NANO -> "Gemini Nano"
        Storyteller.CLAUDE -> ClaudeModel.byId(settings.claudeModel).label
        Storyteller.ON_DEVICE -> LocalModels.byId(settings.localModel).name
    }

    /**
     * The story retold by Gemini Nano or Claude when the listener chose one (issue #7);
     * otherwise, or when anything goes wrong, the template story as it is. Says which, and why.
     */
    private suspend fun retold(narration: Narration): Told {
        val storyteller = storytellerName() ?: return Told(narration, getString(R.string.told_builtin))
        val load: suspend () -> StoryEnhancement? = { withContext(Dispatchers.IO) { currentEnhancement() } }
        // Only the open model takes a while to load.
        val enhancement = (if (settings.storyteller == Storyteller.ON_DEVICE) doing(getString(R.string.loading_storyteller, storyteller), load) else load())
            ?: return Told(narration, getString(R.string.told_unavailable, storyteller))
        val mode = engine.motion.state?.mode ?: return Told(narration, getString(R.string.told_builtin))
        val story = doing(getString(R.string.retelling, narration.poi.title, storyteller)) {
            reassuring(Wait.RETELLING, times = 2) {
                withContext(Dispatchers.IO) { enhancement.enhance(narration, mode, engine.interestWeights) }
            }
        }
        enhancement.lastError?.let { Log.w(TAG, "Could not retell ${narration.poi.title}", it) }
        Log.i(TAG, "Story of ${narration.poi.title}: ${enhancement.lastOutcome}")
        val by = when (enhancement.lastOutcome) {
            EnhanceOutcome.RETOLD -> getString(R.string.told_retold, storyteller)
            EnhanceOutcome.CACHED -> getString(R.string.told_cached, storyteller)
            EnhanceOutcome.OVER_BUDGET -> getString(R.string.told_over_budget, storyteller)
            EnhanceOutcome.FAILED -> getString(R.string.told_failed, storyteller)
            EnhanceOutcome.SKIPPED, null -> getString(R.string.told_skipped)
        }
        return Told(story, by)
    }

    /** Rebuilt when the storyteller, key, model or budget changes; null when it can't be used. */
    private suspend fun currentEnhancement(): StoryEnhancement? {
        val storyteller = settings.storyteller
        val key = if (storyteller == Storyteller.CLAUDE) app.apiKeys.get() ?: return null else null
        if (storyteller == Storyteller.GEMINI_NANO && !NanoStoryEnhancer.supported) return null
        val localModel = LocalModels.byId(settings.localModel)
        val localFile = if (storyteller == Storyteller.ON_DEVICE) app.localModels.file(localModel) ?: return null else null
        val config = listOf(storyteller, key.orEmpty(), settings.claudeModel, settings.monthlyBudgetUsd, localModel.id)
        if (config != enhancementConfig) {
            closeEnhancement()
            enhancementConfig = config
            enhancement = when (storyteller) {
                Storyteller.CLAUDE -> StoryEnhancement(
                    ClaudeStoryEnhancer(key!!, ClaudeModel.byId(settings.claudeModel)),
                    app.retoldStories,
                    settings.monthlyBudgetUsd.toDouble(),
                )
                // Free: no budget.
                Storyteller.GEMINI_NANO -> StoryEnhancement(NanoStoryEnhancer(), app.retoldStories, Double.MAX_VALUE)
                Storyteller.ON_DEVICE -> try {
                    val llama = LlamaModel.load(this, localFile!!, localModel.name)
                    StoryEnhancement(LocalOnDevice(LocalStoryEnhancer(llama, localModel), llama), app.retoldStories, Double.MAX_VALUE)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not load ${localModel.name}", e)
                    null
                }
                Storyteller.BUILT_IN -> null
            }
        }
        return enhancement
    }

    private fun closeEnhancement() {
        (enhancement?.enhancer as? AutoCloseable)?.close()
        enhancement = null
        enhancementConfig = null
    }

    private fun publishUpcoming(now: Long) {
        val items = engine.upcoming().map { story ->
            UpcomingItem(
                title = story.poi.title,
                where = whereLabel(this, story.relative),
                expectedAtMillis = story.etaSeconds?.let { now + it * 1000L },
                point = story.poi.point,
            )
        }
        val path = engine.predictedPath()
        GuideStatus.update {
            it.copy(
                upcoming = items,
                route = path?.points.orEmpty(),
                routeSource = path?.source ?: PathSource.NONE,
            )
        }
    }

    private suspend fun tell(narration: Narration, toldBy: String) {
        val poi = narration.poi
        val item = StoryItem(
            poi.title, narration.text, poi.url, System.currentTimeMillis(),
            also = narration.companions.map { it.title },
            places = (listOf(poi) + narration.companions).map { MapPlace(it.title, it.point) },
            sentences = narration.sentences,
            toldBy = toldBy,
        )
        GuideStatus.update { it.copy(current = item, speaking = true, waiting = null, history = (listOf(item) + it.history).take(GuideStatus.HISTORY_SIZE)) }
        remember(narration, item.timeMillis, toldBy)
        abortStory = false
        try {
            speakStory(item)
        } finally {
            focus.abandon()
            GuideStatus.update { it.copy(speaking = false) }
            warnIfVoiceTooSlow()
        }
        // While the guide waits for the next story, the voice renders the greetings for the next start.
        if (!nextGreetingsPrepared) lifecycleScope.launch { prepareNextGreetings() }
    }

    /** Keeps the story told and the places woven into it in the history (issue #84). */
    private fun remember(narration: Narration, timeMillis: Long, toldBy: String) {
        fun told(poi: Poi, sentences: List<String>) =
            ToldStory(poi.title, poi.lang, poi.pageId, poi.wikidataId, timeMillis, poi.url, sentences, poi.point, toldBy)
        val stories = listOf(told(narration.poi, narration.sentences)) + narration.companions.map { told(it, emptyList()) }
        lifecycleScope.launch(Dispatchers.IO) { app.storyHistory.record(stories) }
    }

    /** Plays a story again while no other story is being told. */
    private suspend fun replay(item: StoryItem) {
        abortStory = false
        try {
            speakStory(item, replay = true)
        } finally {
            focus.abandon()
        }
    }

    /**
     * Speaks [item] piece by piece. A replay asked for meanwhile cuts in: it plays, and then this
     * story goes on from the piece that was cut off. Asking to replay this story starts it over.
     */
    private suspend fun speakStory(item: StoryItem, replay: Boolean = false) {
        val before = GuideStatus.state.value.replaying
        if (replay) GuideStatus.update { it.copy(replaying = item.timeMillis) }
        val first = currentNarrator()
        val pieces = Narrators.pieces(first, item.sentences)
        // Start rendering the whole story right away, also while waiting for audio focus.
        first.prepare(pieces.map { it.text })
        var prepared: Narrator? = first
        var reassured = false
        try {
            var index = 0
            while (index < pieces.size && !abortStory) {
                awaitUnpaused()
                val request = replayRequest
                if (request != null) {
                    replayRequest = null
                    if (request.timeMillis == item.timeMillis) {
                        index = 0
                    } else {
                        speakStory(request, replay = true)
                        prepared = null // The replay replaced what was rendered ahead.
                    }
                    continue
                }
                if (!focus.request()) {
                    delay(1_000)
                    continue
                }
                val narrator = currentNarrator()
                // Render the rest of the story ahead; again if the voice was changed meanwhile.
                if (narrator !== prepared) {
                    narrator.prepare(pieces.drop(index).map { it.text })
                    prepared = narrator
                }
                val text = pieces[index].text
                val completed = if (narrator.isPrepared(text)) {
                    narrator.speak(text)
                } else {
                    // Once per story at most: a slow voice would otherwise keep apologising.
                    val times = if (reassured) 0 else 1
                    reassured = true
                    doing(getString(R.string.preparing_speech)) { reassuring(Wait.PREPARING, times) { narrator.speak(text) } }
                }
                showVoiceNotice(narrator)
                // Cut off by a pause or by a replay: say the piece again afterwards.
                if (completed || !(isPaused() || replayRequest != null)) index++
                // A short breath between sentences sounds more like a person telling a story.
                if (completed && index < pieces.size && pieces[index - 1].endsSentence) narrator.silence(SENTENCE_PAUSE_MILLIS)
            }
            // The last piece may still be playing.
            if (!abortStory) narrator?.drain()
        } finally {
            prepared?.prepare(emptyList())
            if (replay) GuideStatus.update { it.copy(replaying = before) }
        }
    }

    /** Shows [what] as the guide's current activity while [block] runs (issue #65). */
    private suspend fun <T> doing(what: String, block: suspend () -> T): T {
        GuideStatus.update { it.copy(activity = what) }
        try {
            return block()
        } finally {
            GuideStatus.update { it.copy(activity = null) }
        }
    }

    /** Plays a told story again, cutting into the current one; see [speakStory]. */
    private fun requestReplay(storyTime: Long) {
        val state = GuideStatus.state.value
        val story = (listOfNotNull(state.current) + state.history).firstOrNull { it.timeMillis == storyTime } ?: return
        if (story.sentences.isEmpty()) return
        replayRequest = story
        if (userPaused) setUserPaused(false)
        if (state.speaking || state.replaying != null) narrator?.stop() else wake.trySend(Unit)
    }

    /** Shows when another voice reads for the chosen one, e.g. ElevenLabs without a connection (issue #75). */
    private fun showVoiceNotice(narrator: Narrator) {
        val notice = narrator.notice
        if (notice == shownNotice) return
        shownNotice = notice
        GuideStatus.update { it.copy(voiceWarning = notice ?: narratorWarning) }
    }

    /** Tells the user when the chosen voice renders slower than it speaks on this phone. */
    private fun warnIfVoiceTooSlow() {
        val narrator = narrator ?: return
        val factor = narrator.realTimeFactor ?: return
        if (factor <= SLOW_VOICE_FACTOR) return
        GuideStatus.update {
            if (it.voiceWarning != null) it else it.copy(
                voiceWarning = getString(R.string.voice_too_slow, narrator.label),
            )
        }
    }

    private suspend fun awaitUnpaused() {
        while (isPaused()) delay(500)
    }

    private fun isPaused(): Boolean {
        val inCall = focus.isInCall()
        val reason = when {
            inCall -> getString(R.string.pause_call)
            focusPaused -> getString(R.string.pause_other_app)
            else -> null
        }
        val paused = userPaused || inCall || focusPaused
        val current = GuideStatus.state.value
        if (current.paused != paused || current.pauseReason != reason) {
            GuideStatus.update { it.copy(paused = paused, pauseReason = reason) }
        }
        return paused
    }

    private fun setUserPaused(paused: Boolean) {
        userPaused = paused
        if (paused) narrator?.stop()
        isPaused()
        GuideTileService.requestUpdate(this)
    }

    override fun onFocusPaused() {
        focusPaused = true
        narrator?.stop()
        isPaused()
    }

    override fun onFocusResumed() {
        focusPaused = false
        isPaused()
    }

    override fun onFocusLost() {
        focusPaused = false
        abortStory = true
        narrator?.stop()
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val manager = getSystemService(LocationManager::class.java)
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (provider !in manager.allProviders) continue
            try {
                manager.requestLocationUpdates(provider, 2_000L, 5f, locationListener, Looper.getMainLooper())
            } catch (e: SecurityException) {
                Log.w(TAG, "No location permission", e)
                GuideStatus.update { it.copy(message = getString(R.string.location_permission)) }
            }
        }
    }

    private fun stopLocationUpdates() {
        getSystemService(LocationManager::class.java).removeUpdates(locationListener)
    }

    private fun onLocation(location: Location) {
        if (location.provider == LocationManager.GPS_PROVIDER) {
            lastGpsFix = location.time
        } else if (location.time - lastGpsFix < 30_000) {
            return // Coarse network fixes only until GPS kicks in.
        }
        val fix = LocationFix(
            point = GeoPoint(location.latitude, location.longitude),
            timeMillis = location.time,
            speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            bearingDeg = if (location.hasBearing()) location.bearing.toDouble() else null,
            accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
        )
        val motion = engine.onLocation(fix) ?: return
        GuideStatus.update {
            it.copy(
                mode = motion.mode,
                speedKmh = motion.speedMps * 3.6,
                position = motion.fix.point,
                onRail = engine.onRail,
                headingDeg = motion.headingDeg,
                message = it.message?.takeUnless { m -> m == getString(R.string.waiting_location) },
            )
        }
    }

    @SuppressLint("MissingPermission") // Without the permission the notification is simply not shown.
    private fun refreshNotification() {
        if (guideJob == null) return
        val notification = GuideNotification.build(this, GuideStatus.state.value, session)
        try {
            NotificationManagerCompat.from(this).notify(GuideNotification.ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot post notification", e)
        }
    }

    companion object {
        private const val TAG = "GuideService"
        /** Countries are large: look up which one we are in about every 25 km. */
        private const val COUNTRY_RECHECK_M = 25_000.0
        private const val TICK_MILLIS = 3_000L
        private const val SENTENCE_PAUSE_MILLIS = 250L



        /** How long the listener waits before the guide says it is still at it (issue #82). */
        private const val PATIENCE_AFTER_MILLIS = 5_000L
        private const val PATIENCE_AGAIN_MILLIS = 15_000L

        private const val PREFS = "guide"
        private const val LAST_GREETING = "last_greeting"
        private const val SLOW_VOICE_FACTOR = 1.1

        const val ACTION_START = "io.github.atrejoe.travelguide.START"
        const val ACTION_PAUSE = "io.github.atrejoe.travelguide.PAUSE"
        const val ACTION_RESUME = "io.github.atrejoe.travelguide.RESUME"
        const val ACTION_TOGGLE = "io.github.atrejoe.travelguide.TOGGLE"
        const val ACTION_STOP = "io.github.atrejoe.travelguide.STOP"
        const val ACTION_REPLAY = "io.github.atrejoe.travelguide.REPLAY"
        const val EXTRA_STORY = "story"

        /** Starts the guide, and plays the story told at [replayStory] again first when given. */
        fun start(context: Context, replayStory: Long? = null) {
            val intent = Intent(context, GuideService::class.java).setAction(ACTION_START)
            replayStory?.let { intent.putExtra(EXTRA_STORY, it) }
            ContextCompat.startForegroundService(context, intent)
        }

        fun send(context: Context, action: String) {
            context.startService(Intent(context, GuideService::class.java).setAction(action))
        }

        /** Plays the story told at [storyTimeMillis] again. */
        fun replay(context: Context, storyTimeMillis: Long) {
            context.startService(
                Intent(context, GuideService::class.java).setAction(ACTION_REPLAY).putExtra(EXTRA_STORY, storyTimeMillis),
            )
        }
    }
}
