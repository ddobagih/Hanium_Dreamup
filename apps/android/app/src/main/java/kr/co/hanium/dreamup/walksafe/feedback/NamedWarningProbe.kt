package kr.co.hanium.dreamup.walksafe.feedback

import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Optional, memory-only evidence. Writers never wait; a missed write never controls delivery. */
internal class NamedWarningProbe {
    internal class Window(val id: Long, val startMs: Long, val panel: Long, val epoch: WalkRuntimeEpoch?)
    internal class Origin(val probe: NamedWarningProbe, val window: Window, val frameId: Long, val captureMs: Long)
    internal class Capture(val origin: Origin, val ordinal: Long)
    internal class Receipt(val capture: Capture, val exact: WeakReference<Any>, val ready: Boolean)
    internal class Row(val ordinal: Long, val offsetMs: Long, val stages: Int, val depth: Int,
        val immediatePolicy: Int, val readyPolicy: Int, val rejections: Int, val deliveryOrdinals: LongArray,
        val levels: IntArray, val deliveryStages: IntArray, val events: IntArray)
    internal class Cut(val windowId: Long, val startedMs: Long, val total: Long, val evicted: Long,
        val contentionDrops: Long, val deliveryDrops: Long, val rows: List<Row>)
    private class Delivery(val row: State, val ordinal: Long, val owner: WeakReference<FeedbackDeliveryOwner>, val level: Int) {
        var actor: WeakReference<Any>? = null
        var id: String? = null
        var events = 0
        var stages = 0
    }
    private class State(val capture: Capture, val depth: Int) {
        var stages = 0
        var immediate = 0
        var ready = 0
        var rejections = 0
        val deliveries = ArrayList<Delivery>(2)
    }
    private val lock = ReentrantLock()
    private val drops = AtomicLong()
    @Volatile private var window: Window? = null
    private val rows = ArrayDeque<State>(CAPACITY)
    private var serial = 0L
    private var total = 0L
    private var deliverySerial = 0L
    private var deliveryDrops = 0L

    // Schema 2: immutable numeric-only publication. All arrays are private and frozen once shared.
    // The volatile reference is the commit point; a reader can linearize before an in-flight commit.
    // Contention drops remain outside this transaction and are deliberately not exported.
    private class NumericExport(
        val schema: Int, val windowId: Long, val startMs: Long, val total: Long,
        val evicted: Long, val deliveryDrops: Long, val pages: Array<Array<LongArray?>?>,
    )
    @Volatile private var numericExport: NumericExport? = null

    // Schema 3 has one immutable primitive array and no live object links.
    @Volatile private var sealedWarning: LongArray? = null
    private var sealClaimed = false // guarded by lock; one attempt per successfully claimed window

    sealed interface SealAttempt
    enum class SealResult : SealAttempt {
        SEALED, INACTIVE, WRONG_WINDOW, INVALID_BRACKET, BUSY, ALREADY_SEALED, RETIRED, BUSY_AFTER_CLAIM, NO_ROWS,
    }
    private class SealClaim(val window: Window, val root: NumericExport, val lo: Long, val hi: Long,
        val uncertainty: Long, val now: Long) : SealAttempt

    // For the foreground owner only. Capture this exact token at the start of the
    // independently aligned observation, not by reacquiring a window at seal time.
    fun windowForSeal(panel: Long, epoch: WalkRuntimeEpoch): Window? =
        window?.takeIf { it.panel == panel && it.epoch == epoch }

    fun sealSymptom(expected: Window, lo: Long, hi: Long, uncertainty: Long, now: Long): SealResult =
        when (val attempt = claimSeal(expected, lo, hi, uncertainty, now)) {
            is SealResult -> attempt
            is SealClaim -> publishSeal(attempt, packSeal(attempt))
        }

    private fun claimSeal(expected: Window, lo: Long, hi: Long, uncertainty: Long, now: Long): SealAttempt {
        val start = expected.startMs
        if (start < 0 || lo <= start || hi < lo || hi - lo > 15_000 ||
            uncertainty !in 0L..250L || lo - start <= uncertainty || hi - lo < 2 * uncertainty ||
            now < hi || now - hi < uncertainty || now - hi > 5_000) return SealResult.INVALID_BRACKET
        if (!lock.tryLock()) return SealResult.BUSY
        try {
            val current = window ?: return SealResult.INACTIVE
            if (current !== expected || current.epoch == null) return SealResult.WRONG_WINDOW
            if (sealClaimed) return SealResult.ALREADY_SEALED
            val claim = SealClaim(current, checkNotNull(numericExport), lo, hi, uncertainty, now)
            sealClaimed = true
            return claim
        } finally {
            lock.unlock()
        }
    }

    private fun packSeal(claim: SealClaim): LongArray {
        val (start, lower, upper) = Triple(claim.root.startMs, claim.lo - claim.uncertainty, claim.hi + claim.uncertainty)
        val root = claim.root
        val words = LongArray(SEAL_HEADER + (root.total - root.evicted).toInt() * ROW_WORDS)
        val header = longArrayOf(3L, root.windowId, start, claim.lo, claim.hi, claim.uncertainty, claim.now,
            root.total, root.evicted, root.deliveryDrops)
        header.copyInto(words)
        var end = SEAL_HEADER
        for (index in root.evicted until root.total) {
            val slot = (index and (CAPACITY - 1).toLong()).toInt()
            val row = checkNotNull(checkNotNull(root.pages[slot / PAGE_SIZE])[slot % PAGE_SIZE])
            if (row[1] < lower - start || row[1] > upper - start) continue
            row.copyInto(words, end)
            end += ROW_WORDS
        }
        return if (end == words.size) words else words.copyOf(end)
    }

    private fun publishSeal(claim: SealClaim, words: LongArray): SealResult {
        // No retry: after claim, even contention consumes this window's one-shot.
        if (!lock.tryLock()) return SealResult.BUSY_AFTER_CLAIM
        try {
            if (window !== claim.window) return SealResult.RETIRED
            if (words.size == SEAL_HEADER) return SealResult.NO_ROWS
            sealedWarning = words
            return SealResult.SEALED
        } finally {
            lock.unlock()
        }
    }

    private fun publishNumeric(changed: State? = null) {
        val w = checkNotNull(window)
        val oldPages = numericExport?.pages
        val pages = if (changed == null) oldPages ?: arrayOfNulls(PAGE_SIZE) else {
            val slot = ((changed.capture.ordinal - 1) and (CAPACITY - 1).toLong()).toInt()
            val pageIndex = slot / PAGE_SIZE
            val root = checkNotNull(oldPages).copyOf()
            val page = root[pageIndex]?.copyOf() ?: arrayOfNulls(PAGE_SIZE)
            val words = LongArray(15)
            words[0] = changed.capture.ordinal
            words[1] = changed.capture.origin.captureMs - w.startMs
            words[2] = changed.stages.toLong()
            words[3] = changed.depth.toLong()
            words[4] = changed.immediate.toLong()
            words[5] = changed.ready.toLong()
            words[6] = changed.rejections.toLong()
            for (i in changed.deliveries.indices) {
                val d = changed.deliveries[i]
                val j = 7 + 4 * i
                words[j] = d.ordinal
                words[j + 1] = d.level.toLong()
                words[j + 2] = d.stages.toLong()
                words[j + 3] = d.events.toLong()
            }
            page[slot % PAGE_SIZE] = words
            root[pageIndex] = page
            root
        }
        numericExport = NumericExport(2, w.id, w.startMs, total, total - rows.size, deliveryDrops, pages)
    }

    private inline fun updateRow(row: State, mutate: () -> Boolean) {
        if (mutate()) publishNumeric(row)
    }

    fun open(startMs: Long) = openScoped(startMs, 0L, null)
    fun openScoped(startMs: Long, panel: Long, epoch: WalkRuntimeEpoch?) = lock.withLock {
        val old = window
        if (old != null && old.panel == panel && old.epoch == epoch) return@withLock
        clear()
        window = Window(++serial, startMs, panel, epoch)
        publishNumeric()
    }
    fun retire() = lock.withLock { clear() }
    private fun clear() {
        sealedWarning = null
        sealClaimed = false
        numericExport = null
        window = null
        rows.clear(); total = 0L; deliverySerial = 0L; deliveryDrops = 0L; drops.set(0L)
    }
    fun begin(frameId: Long, captureMs: Long): Origin? = window?.takeIf {
        frameId > 0 && captureMs > it.startMs // same millisecond as start is ambiguous, not admitted
    }?.let { Origin(this, it, frameId, captureMs) }
    fun finish(origin: Origin, depth: Int): Capture? = write {
        if (window !== origin.window) return@write null
        val capture = Capture(origin, ++total)
        if (rows.size == CAPACITY) rows.removeFirst()
        val row = State(capture, depth)
        rows.addLast(row)
        publishNumeric(row)
        capture
    }
    fun admit(capture: Capture, frameId: Long, captureMs: Long, epoch: WalkRuntimeEpoch, receipt: Any): Receipt? = write {
        if (capture.origin.frameId != frameId || capture.origin.captureMs != captureMs ||
            (capture.origin.window.epoch != null && capture.origin.window.epoch != epoch)) return@write null
        val row = row(capture) ?: return@write null
        if (row.stages and ADMITTED != 0) return@write null
        row.stages = row.stages or ADMITTED
        publishNumeric(row)
        Receipt(capture, WeakReference(receipt), false)
    }
    fun stage(proof: Receipt?, stage: Int) {
        if (proof == null) return
        write { row(proof.capture)?.let { r ->
            updateRow(r) { val old = r.stages; r.stages = old or stage; old != r.stages }
        } }
    }
    fun readyCopy(proof: Receipt?, receipt: Any): Receipt? {
        if (proof == null || proof.ready || proof.exact.get() !== receipt) return null
        return write {
            val row = row(proof.capture) ?: return@write null
            updateRow(row) {
                val old = row.stages; row.stages = old or READY_STORED; old != row.stages
            }
            Receipt(proof.capture, proof.exact, true)
        }
    }
    fun policy(proof: Receipt, state: Int, rejections: Int) {
        write { row(proof.capture)?.let {
            val old = if (proof.ready) it.ready else it.immediate
            val oldRejections = it.rejections
            if (proof.ready) it.ready = state else it.immediate = state
            it.rejections = oldRejections or rejections
            if (old != state || oldRejections != it.rejections) publishNumeric(it)
        } }
    }
    fun reserve(proof: Receipt, owner: FeedbackDeliveryOwner, level: Int) {
        write {
            val row = row(proof.capture) ?: return@write
            if (row.deliveries.size == 2) { deliveryDrops++; publishNumeric(); return@write }
            row.deliveries.add(Delivery(row, ++deliverySerial, WeakReference(owner), level))
            owner.namedWarningProbe = this
            publishNumeric(row)
        }
    }
    fun deliveryStage(owner: FeedbackDeliveryOwner, stage: Int) {
        write { byOwner(owner)?.let { d ->
            updateRow(d.row) { val old = d.stages; d.stages = old or stage; old != d.stages }
        } }
    }
    fun register(owner: FeedbackDeliveryOwner, actor: Any, id: String) {
        write {
            val d = byOwner(owner) ?: return@write
            if (d.id != null) return@write
            d.actor = WeakReference(actor); d.id = id; d.events = REGISTERED
            publishNumeric(d.row)
        }
    }
    fun event(actor: Any, id: String?, event: Int) {
        if (id == null || !id.startsWith("risk-")) return
        write {
            for (r in rows) for (d in r.deliveries) {
                if (d.id != id || d.actor?.get() !== actor) continue
                if (event == ACCEPTED || d.events and TERMINAL == 0) {
                    updateRow(r) { val old = d.events; d.events = old or event; old != d.events }
                }
                return@write
            }
        }
    }
    private fun byOwner(owner: FeedbackDeliveryOwner): Delivery? {
        for (r in rows) for (d in r.deliveries) if (d.owner.get() === owner) return d
        return null
    }
    private fun row(capture: Capture): State? = if (window !== capture.origin.window) null
        else rows.firstOrNull { it.capture === capture }
    private inline fun <T> write(block: () -> T): T? {
        if (window == null) return null
        if (!lock.tryLock()) { drops.incrementAndGet(); return null }
        return try { block() } finally { lock.unlock() }
    }
    /** A detached numeric copy. Null means no active cut; zero stage means unobserved. */
    fun snapshot(): Cut? = lock.withLock {
        val w = window ?: return null
        Cut(w.id, w.startMs, total, total - rows.size, drops.get(), deliveryDrops, rows.map { r ->
            val ds = r.deliveries
            Row(r.capture.ordinal, r.capture.origin.captureMs - w.startMs, r.stages, r.depth,
                r.immediate, r.ready, r.rejections, LongArray(ds.size) { ds[it].ordinal },
                IntArray(ds.size) { ds[it].level }, IntArray(ds.size) { ds[it].stages }, IntArray(ds.size) { ds[it].events })
        })
    }
    companion object {
        private const val CAPACITY = 64
        private const val PAGE_SIZE = 8
        private const val SEAL_HEADER = 10
        private const val ROW_WORDS = 15
        const val ADMITTED = 1; const val REPORT_REFUSED = 2; const val METRIC_WITHDRAWN = 4
        const val PUBLICATION_PASSED = 8; const val READY_STORED = 16; const val RECEIPT_REJECTED = 32
        const val ALERT_ALLOWED = 64; const val ALERT_BLOCKED = 128
        const val LIFECYCLE_BLOCKED = 1; const val PRODUCER_BLOCKED = 2; const val START_BLOCKED = 4
        const val CLAIMED = 8; const val VIBRATION_ACCEPTED = 16
        const val REGISTERED = 1; const val ATTEMPT = 2; const val ACCEPTED = 4; const val STARTED = 8
        const val DONE = 16; const val FAILED = 32; const val CANCELLED = 64; const val OTHER_TERMINAL = 128
        private const val TERMINAL = DONE or FAILED or CANCELLED or OTHER_TERMINAL
    }
}
