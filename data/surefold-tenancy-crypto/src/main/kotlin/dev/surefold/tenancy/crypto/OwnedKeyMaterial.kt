package dev.surefold.tenancy.crypto

import dev.surefold.Clock
import dev.surefold.Shared
import dev.surefold.fail.Either
import dev.surefold.resourceScope
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** One transferred source array, retained independently of its views and admitted uses. */
internal class OwnedKeyMaterial private constructor(
    private val identity: KeyIdentity,
    private val source: ByteArray,
    private val hardDeadline: Instant,
    private val onTerminal: () -> Unit,
) {
    private data class State(
        val retained: Boolean = true,
        val revoked: Boolean = false,
        val zeroed: Boolean = false,
        val notified: Boolean = false,
        val views: Set<Any> = emptySet(),
    ) {
        /** Forgotten with no views left: the source goes once its last use is out. */
        val unheld get() = !revoked && !retained && views.isEmpty()
    }

    private val state = Shared(State())

    // Spec 0004: a use adds itself here, then reads the state; a step commits the state, then reads this.
    private val inUse = AtomicInteger(0)

    // Spec 0004: the working copy of every use in flight, so revoke can wipe them without a step per use.
    private val copies = ConcurrentHashMap<Any, ByteArray>()

    fun borrow(clock: Clock): Either<KeyError, KeyView> = borrow(clock) {}

    fun borrow(
        clock: Clock,
        beforeAdmission: (closeExact: () -> Unit) -> Unit,
    ): Either<KeyError, KeyView> = resourceScope {
        refused(clock)?.let { return@resourceScope Either.Left(it) }
        val id = Any()
        val closeExact = { change { it.copy(views = it.views - id) } }
        var handedOver = false
        onRelease { _ ->
            if (!handedOver) closeExact()
        }
        beforeAdmission(closeExact)
        val admitted = modify {
            if (it.revoked || it.zeroed) it to false else it.copy(views = it.views + id) to true
        }
        if (!admitted) return@resourceScope Either.Left(denied)
        val view = object : KeyView {
            override val identity: KeyIdentity = this@OwnedKeyMaterial.identity
            override fun <A> using(block: (ByteArray) -> A): Either<KeyError, A> = use(id, clock, block)
            override fun close() = closeExact()
        }
        handedOver = true
        Either.Right(view)
    }

    fun forget() = change { it.copy(retained = false) }

    fun revoke() = change { it.copy(retained = false, revoked = true) }

    private fun <A> use(id: Any, clock: Clock, block: (ByteArray) -> A): Either<KeyError, A> = resourceScope {
        refused(clock, id)?.let { return@resourceScope Either.Left(it) }
        val token = Any()
        // The use is counted before it reads the source, so the terminal wipe waits for it (spec 0004).
        inUse.incrementAndGet()
        onRelease { _ -> leave(token) }
        val copy = source.copyOf()
        copies[token] = copy
        // Read after the copy is mapped: a revoke not seen here wipes the copy once it commits. A source zeroed
        // during the copy is seen here too, so a torn copy never reaches the callback.
        refused(clock, id)?.let { return@resourceScope Either.Left(it) }
        val answer = block(copy)
        refused(clock)?.let { return@resourceScope Either.Left(it) }
        Either.Right(answer)
    }

    private fun leave(token: Any) {
        copies.remove(token)?.fill(0)
        if (inUse.decrementAndGet() == 0) releaseTerminal()
    }

    // The clock is read before the state, so a revoke at that read still refuses with Denied.
    private fun refused(clock: Clock, view: Any? = null): KeyError? {
        val expired = !clock.now().isBefore(hardDeadline)
        val current = state.peek()
        val closed = view != null && view !in current.views
        if (current.revoked || current.zeroed || closed) return denied
        if (!expired) return null
        forget()
        return KeyError.Unavailable("the key view has expired")
    }

    private fun change(update: (State) -> State) = modify { update(it) to Unit }

    private fun <A> modify(update: (State) -> Pair<State, A>): A = resourceScope {
        onRelease { _ -> releaseTerminal() }
        state.modify(update)
    }

    // Runs after every step and after the last use out, so whichever of the two goes second sees the other.
    private fun releaseTerminal() {
        if (inUse.get() == 0) zeroIfUnheld()
        val current = state.peek()
        if (current.zeroed || current.revoked) source.fill(0)
        if (current.revoked) copies.values.forEach { it.fill(0) }
        val terminal = current.zeroed || (current.revoked && inUse.get() == 0)
        if (terminal && !current.notified) {
            onTerminal()
            state.update { it.copy(notified = true) }
        }
    }

    // A step, taken once: by the step that left the material unheld, or by the last use out after it. The count is
    // read again inside the step: a view borrowed and closed since the caller's read may have admitted a use.
    private fun zeroIfUnheld() {
        if (!state.peek().let { it.unheld && !it.zeroed }) return
        state.update { if (it.unheld && inUse.get() == 0) it.copy(zeroed = true) else it }
    }

    companion object {
        private val denied = KeyError.Denied("the key view is unavailable")

        fun take(
            identity: KeyIdentity,
            key: DataKey,
            hardDeadline: Instant,
            onTerminal: () -> Unit = {},
        ): Either<KeyError, OwnedKeyMaterial> {
            if (identity.owner != key.owner || identity.purpose != key.purpose || identity.version != key.version) {
                key.material.fill(0)
                return Either.Left(KeyError.Invalid("the key metadata does not match"))
            }
            return Either.Right(OwnedKeyMaterial(identity, key.material, hardDeadline, onTerminal))
        }
    }
}
