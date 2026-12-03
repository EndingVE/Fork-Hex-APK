package ly.anoma.hex.keyboard

import ly.anoma.hex.speech.SpeechPhase

enum class DictationStage { Mic, Recording, Transcribing, Done }

/**
 * Which picture the Hex key shows. The recogniser publishes Idle just before it inserts the text, so
 * after Transcribing an Idle is held for [GRACE_MS] waiting for [done]; if the insert arrives the key
 * shows the check, otherwise (empty result, error, cancel) it goes straight back to the mic.
 */
internal class DictationFlow {
    var stage = DictationStage.Mic
        private set
    private var graceLeft = 0f
    private var holdLeft = 0f

    /** True when nothing is pending, so no frames are needed. */
    val idle: Boolean get() = stage == DictationStage.Mic

    fun phase(p: SpeechPhase) {
        when (p) {
            SpeechPhase.Opening, SpeechPhase.Listening -> enter(DictationStage.Recording)
            SpeechPhase.Transcribing, SpeechPhase.Structuring -> enter(DictationStage.Transcribing)
            SpeechPhase.Idle -> when (stage) {
                DictationStage.Transcribing -> graceLeft = GRACE_MS
                DictationStage.Recording -> enter(DictationStage.Mic)
                else -> Unit
            }
        }
    }

    fun done() {
        if (stage == DictationStage.Transcribing && graceLeft > 0f) enter(DictationStage.Done)
    }

    fun advance(ms: Float) {
        if (stage == DictationStage.Transcribing && graceLeft > 0f) {
            graceLeft -= ms
            if (graceLeft <= 0f) enter(DictationStage.Mic)
        } else if (stage == DictationStage.Done) {
            holdLeft -= ms
            if (holdLeft <= 0f) enter(DictationStage.Mic)
        }
    }

    private fun enter(next: DictationStage) {
        stage = next
        graceLeft = 0f
        holdLeft = if (next == DictationStage.Done) DONE_HOLD_MS else 0f
    }

    companion object {
        const val GRACE_MS = 80f
        const val DONE_HOLD_MS = 900f
    }
}

/**
 * Everything the dictation key animates, as numbers the views only have to draw:
 * [mic] (1 = microphone), [arc] (fraction of the ring or spinner arc), [check] (stroke drawn so far),
 * [wave] (how much of the wave is revealed), [spin] (degrees), [breath] and the [bars].
 * Shape changes are springs, so a change of stage always continues from where the last one was.
 * With [reduced] (system "remove animations") they are short linear fades, nothing overshoots,
 * the wave does not breathe and the spinner keeps one length.
 */
internal class DictationMotion(val reduced: Boolean = false) {
    private val flow = DictationFlow()
    private val micCh = Channel(reduced, 1f)
    private val arcCh = Channel(reduced, 0f)
    private val waveCh = Channel(reduced, 0f)
    private val stripCh = Channel(reduced, 0f)
    private val checkTween = Tween(if (reduced) FADE_MS else CHECK_MS)
    private val amp = AmplitudeSmoother()
    private var last = DictationStage.Mic
    private var spinMs = 0f
    private var breathMs = 0f

    val bars = WaveHistory(WAVE_BARS, WAVE_STEP_MS)
    val stage: DictationStage get() = flow.stage

    val mic: Float get() = micCh.value.coerceAtLeast(0f)
    val arc: Float get() = arcCh.value.coerceAtLeast(0f)
    val wave: Float get() = waveCh.value.coerceAtLeast(0f)
    /** 1 while the strip is the recording bar (Recording and Transcribing): suggestions hidden, cancel shown. */
    val strip: Float get() = stripCh.value.coerceAtLeast(0f)
    val check: Float get() = checkTween.value
    val spin: Float get() = SpinnerArc.rotation(spinMs)
    val smoothLevel: Float get() = amp.level
    val quiet: Boolean get() = amp.quiet
    var breath = 0f
        private set

    fun phase(p: SpeechPhase) { flow.phase(p); sync() }
    fun done() { flow.done(); sync() }
    fun level(rms: Float) = amp.feed(rms)

    /** Moves everything by [ms]. Returns true while another frame is needed. */
    fun advance(ms: Float): Boolean {
        flow.advance(ms)
        sync()
        val s = flow.stage
        if (s == DictationStage.Transcribing) {
            spinMs = (spinMs + ms) % SPIN_LOOP_MS
            arcCh.target = if (reduced) REDUCED_ARC else SpinnerArc.sweep(spinMs)
        } else if (s == DictationStage.Done && arcCh.value > 0.001f) {
            spinMs = (spinMs + ms) % SPIN_LOOP_MS
        }
        micCh.advance(ms); arcCh.advance(ms); waveCh.advance(ms); stripCh.advance(ms)
        checkTween.advance(ms)
        amp.advance(ms)
        if (s == DictationStage.Recording) breathMs = (breathMs + ms) % Breath.PERIOD_MS
        breath = if (reduced || s != DictationStage.Recording && waveCh.value <= 0.001f) 0f
        else Breath.at(breathMs) * waveCh.value.coerceIn(0f, 1f)
        if (waveCh.settled && waveCh.target == 0f) bars.clear() else bars.advance(ms, amp.level)
        return s != DictationStage.Mic || !flow.idle || !micCh.settled || !arcCh.settled ||
            !waveCh.settled || !stripCh.settled || !checkTween.done
    }

    private fun sync() {
        val s = flow.stage
        if (s == last) return
        last = s
        when (s) {
            DictationStage.Mic -> {
                micCh.target = 1f; arcCh.target = 0f; waveCh.target = 0f; stripCh.target = 0f
                if (checkTween.value > 0f) checkTween.start(checkTween.value, 0f)
            }
            DictationStage.Recording -> {
                micCh.target = 0f; arcCh.target = 1f; waveCh.target = 1f; stripCh.target = 1f
                checkTween.start(0f, 0f)
                breathMs = 0f; amp.reset(); bars.clear()
            }
            DictationStage.Transcribing -> {
                micCh.target = 0f; waveCh.target = 0f; stripCh.target = 1f
                spinMs = 0f
                arcCh.target = if (reduced) REDUCED_ARC else SpinnerArc.sweep(0f)
            }
            DictationStage.Done -> {
                micCh.target = 0f; arcCh.target = 0f; waveCh.target = 0f; stripCh.target = 0f
                checkTween.start(0f, 1f)
            }
        }
    }

    private companion object {
        const val CHECK_MS = 250f
        const val FADE_MS = 120f
        const val REDUCED_ARC = 0.35f
        const val SPIN_LOOP_MS = 7000f
        const val WAVE_BARS = 29
        const val WAVE_STEP_MS = 50f
    }
}

/** One animated number: a spring, or a short linear fade in reduced-motion mode. */
private class Channel(private val reduced: Boolean, initial: Float) {
    private val spring = Spring(initial)
    private var from = initial
    private var now = initial
    private var goal = initial
    private var elapsed = FADE_MS

    var target: Float
        get() = goal
        set(x) {
            if (x == goal) return
            goal = x
            if (reduced) { from = now; elapsed = 0f } else spring.target = x
        }

    val value: Float get() = if (reduced) now else spring.value
    val settled: Boolean get() = if (reduced) elapsed >= FADE_MS else spring.settled

    fun advance(ms: Float) {
        if (!reduced) { spring.advance(ms); return }
        if (elapsed >= FADE_MS) return
        elapsed += ms
        val p = (elapsed / FADE_MS).coerceIn(0f, 1f)
        now = if (p >= 1f) goal else from + (goal - from) * p
    }

    private companion object { const val FADE_MS = 120f }
}
