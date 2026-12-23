package com.x.feature.wechat

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

class MessageTimeCaptureLifecycleTest {
    private val originalMillis = 1_700_000_000_123L

    @Before
    fun resetNativeMethods() {
        NativeMethods.calls.clear()
        NativeMethods.output = { StringBuilder("昨天 晚上8:05") }
    }

    @Test
    fun nestedCapturesPopIndependentlyAndEndedCleanupDoesNotTouchTheOuterCapture() {
        val formatter = formatter()
        val context = ContextWrapper(null)
        val closeOuter = formatter.beginCapture()
        val outer = current(formatter)!!
        record(outer, context, MessageTimeFormatProfile(0, emptyList()), "星期一")
        val closeInner = formatter.beginCapture()
        record(current(formatter)!!, context, MessageTimeFormatProfile(1, listOf(true)), "昨天")

        val inner = formatter.endCapture(originalMillis, "昨天")
        assertEquals(MessageTimeFormatProfile(1, listOf(true)), inner.binding!!.profile)
        assertFalse(inner.canReusePrevious)
        closeInner()
        closeInner()
        assertSame(outer, current(formatter))

        val closeNewInner = formatter.beginCapture()
        val newInner = current(formatter)
        closeInner()
        assertSame(newInner, current(formatter))
        closeNewInner()
        assertSame(outer, current(formatter))
        val result = formatter.endCapture(originalMillis, "星期一")
        assertEquals(MessageTimeFormatProfile(0, emptyList()), result.binding!!.profile)
        assertSame(context, result.binding.context)
        closeOuter()
        assertNull(current(formatter))
        assertFalse(formatter.endCapture(originalMillis, "星期一").canReusePrevious)
    }

    @Test
    fun cleanupOnlyRemovesItsOwnCaptureEvenWhenAnInnerCaptureIsStillActive() {
        val stack = MessageTimeCaptureStack()
        val closeOuter = stack.begin()
        val closeInner = stack.begin()
        val inner = stack.current
        closeOuter()
        closeOuter()
        assertSame(inner, stack.current)
        assertSame(inner, stack.end())
        assertNull(stack.current)
        assertNull(stack.end())

        val closeFresh = stack.begin()
        val fresh = stack.current
        closeInner()
        closeOuter()
        assertSame(fresh, stack.current)
        closeFresh()
        closeFresh()
        assertNull(stack.current)
    }

    @Test
    fun captureStacksAreIsolatedBetweenThreads() {
        val stack = MessageTimeCaptureStack()
        val closeOuter = stack.begin()
        val outer = stack.current
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                assertNull(stack.current)
                val close = stack.begin()
                val own = stack.current
                assertSame(own, stack.end())
                close()
                assertNull(stack.current)
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        try {
            worker.start()
            worker.join()
            failure.get()?.let { throw it }
            assertSame(outer, stack.current)
        } finally {
            closeOuter()
        }
    }

    @Test
    fun lifecycleIncludesAfterBindAndRunsCleanupsInReverseOrder() {
        val events = ArrayList<String>()
        val result = ChatBindLifecycle.run { cleanups ->
            events.add("before-one")
            cleanups.add { events.add("close-one") }
            events.add("before-two")
            cleanups.add { events.add("close-two") }
            events.add("host")
            events.add("after")
            "host-result"
        }
        assertEquals("host-result", result)
        assertEquals(listOf("before-one", "before-two", "host", "after", "close-two", "close-one"), events)
    }

    @Test
    fun hostFailureReleasesEveryCaptureWithoutReplacingTheHostException() {
        val formatter = formatter()
        val events = ArrayList<String>()
        val hostFailure = IllegalStateException("host")
        val thrown = assertThrows(IllegalStateException::class.java) {
            ChatBindLifecycle.run<Unit> { cleanups ->
                val close = formatter.beginCapture()
                cleanups.add { events.add("capture"); close() }
                cleanups.add { events.add("broken"); error("cleanup") }
                throw hostFailure
            }
        }
        assertSame(hostFailure, thrown)
        assertEquals(listOf("broken", "capture"), events)
        assertNull(current(formatter))
        assertFalse(formatter.endCapture(originalMillis, "昨天").canReusePrevious)
    }

    @Test
    fun afterBindFailureAlsoReleasesTheCapture() {
        val formatter = formatter()
        val failure = IllegalArgumentException("after-bind")
        assertSame(failure, assertThrows(IllegalArgumentException::class.java) {
            ChatBindLifecycle.run<Unit> { cleanups ->
                cleanups.add(formatter.beginCapture())
                assertTrue(current(formatter) != null)
                throw failure
            }
        })
        assertNull(current(formatter))
    }

    @Test
    fun failedNestedLifecycleLeavesTheOuterCaptureIntact() {
        val formatter = formatter()
        ChatBindLifecycle.run { outerCleanups ->
            outerCleanups.add(formatter.beginCapture())
            val outer = current(formatter)
            assertThrows(IllegalStateException::class.java) {
                ChatBindLifecycle.run<Unit> { innerCleanups ->
                    innerCleanups.add(formatter.beginCapture())
                    error("inner-host")
                }
            }
            assertSame(outer, current(formatter))
            assertTrue(formatter.endCapture(originalMillis, "星期一").canReusePrevious)
        }
        assertNull(current(formatter))
    }

    @Test
    fun aThrowingCleanupDoesNotReplaceSuccessfulHostResultOrSkipOlderCleanups() {
        var released = false
        assertEquals("host-result", ChatBindLifecycle.run { cleanups ->
            cleanups.add { released = true }
            cleanups.add { error("cleanup") }
            "host-result"
        })
        assertTrue(released)
    }

    @Test
    fun onlyACaptureWithNoFormatterCallsAndNoOverflowCanReuseThePreviousBinding() {
        val formatter = formatter()
        assertFalse(formatter.endCapture(originalMillis, "昨天").canReusePrevious)
        val close = formatter.beginCapture()
        val untouched = formatter.endCapture(originalMillis, "昨天")
        assertNull(untouched.binding)
        assertTrue(untouched.canReusePrevious)
        close()
        assertFalse(formatter.endCapture(originalMillis, "昨天").canReusePrevious)

        formatter.beginCapture()
        current(formatter)!!.hadCalls = true
        val failedCall = formatter.endCapture(originalMillis, "昨天")
        assertNull(failedCall.binding)
        assertFalse(failedCall.canReusePrevious)

        formatter.beginCapture()
        current(formatter)!!.overflow = true
        val overflow = formatter.endCapture(originalMillis, "昨天")
        assertNull(overflow.binding)
        assertFalse(overflow.canReusePrevious)
    }

    @Test
    fun mismatchedAndAmbiguousFormatterCallsNeverAllowPreviousBindingReuse() {
        val formatter = formatter()
        val context = ContextWrapper(null)
        for (ambiguous in listOf(false, true)) {
            formatter.beginCapture()
            val capture = current(formatter)!!
            record(capture, context, MessageTimeFormatProfile(0, emptyList()), "星期一")
            if (ambiguous) {
                capture.calls.add(capture.calls.single().copy(profile = MessageTimeFormatProfile(1, listOf(true))))
            }
            val result = formatter.endCapture(originalMillis, if (ambiguous) "星期一" else "昨天")
            assertNull(result.binding)
            assertFalse(result.canReusePrevious)
            assertNull(current(formatter))
        }
    }

    @Test
    fun precomputedNativeCallIsReusedByLaterBindWithoutLocalCapture() {
        val formatter = formatter()
        val context = ContextWrapper(null)
        val profile = MessageTimeFormatProfile(2, listOf(true, false))
        formatter.rememberCall(originalMillis, "昨天", profile, 0, context)
        val close = formatter.beginCapture()
        val result = formatter.endCapture(originalMillis, "昨天")
        assertEquals(profile, result.binding!!.profile)
        assertSame(context, result.binding.context)
        assertTrue(result.canReusePrevious)
        close()

        formatter.beginCapture()
        assertNull(formatter.endCapture(originalMillis, "今天").binding)
        formatter.beginCapture()
        assertNull(formatter.endCapture(originalMillis + 1L, "昨天").binding)
    }

    @Test
    fun ambiguousOrMissingPrecomputedCallsNeverCreateABinding() {
        val formatter = formatter()
        val context = ContextWrapper(null)
        formatter.rememberCall(originalMillis, "昨天",
                MessageTimeFormatProfile(0, emptyList()), 0, context)
        formatter.rememberCall(originalMillis, "昨天",
                MessageTimeFormatProfile(1, listOf(true)), 0, context)
        formatter.beginCapture()
        assertNull(formatter.endCapture(originalMillis, "昨天").binding)
        formatter.beginCapture()
        assertNull(formatter.endCapture(originalMillis + 5L, "昨天").binding)
        formatter.beginCapture()
        assertNull(formatter.endCapture(originalMillis, "今天").binding)
    }

    @Test
    fun defaultBindingReplaysFourParamChatFormatterWithFalseFlags() {
        val formatter = formatter()
        val context = ContextWrapper(null)
        val binding = formatter.defaultBinding(context)!!
        assertEquals(MessageTimeFormatProfile(2, listOf(false, false)), binding.profile)
        NativeMethods.output = { "今天 08:05" }
        assertEquals("今天 08:05", formatter.format(originalMillis, binding))
        assertEquals(listOf(false, false), NativeMethods.calls.last().flags)
        assertNull(formatter.defaultBinding(null))
    }

    @Test
    fun reflectionReplayPreservesContextMillisecondsFlagsAndTheCompleteNativeResult() {
        val formatter = formatter()
        val context = ContextWrapper(null)
        val expected = StringBuilder("星期一\u00a0下午8:05")
        NativeMethods.output = { expected }
        val profiles = listOf(MessageTimeFormatProfile(0, emptyList()),
                MessageTimeFormatProfile(1, listOf(true)), MessageTimeFormatProfile(1, listOf(false)),
                MessageTimeFormatProfile(2, listOf(false, false)), MessageTimeFormatProfile(2, listOf(true, false)),
                MessageTimeFormatProfile(2, listOf(false, true)), MessageTimeFormatProfile(2, listOf(true, true)))
        for (profile in profiles) {
            val binding = MessageTimeNativeFormat.Binding(profile, context)
            assertSame(expected, formatter.format(originalMillis, binding))
            val call = NativeMethods.calls.last()
            assertSame(context, call.context)
            assertEquals(originalMillis, call.millis)
            assertEquals(profile.flags, call.flags)
        }
        assertEquals(profiles.size, NativeMethods.calls.size)
    }

    @Test
    fun reflectionReplayRestoresThePreviousReplayGuardOnSuccessAndFailure() {
        val formatter = formatter()
        val context = ContextWrapper(null)
        val binding = MessageTimeNativeFormat.Binding(MessageTimeFormatProfile(0, emptyList()), context)
        val guard = replayGuard(formatter)
        for (previous in listOf<Boolean?>(null, false, true)) {
            if (previous == null) guard.remove() else guard.set(previous)
            NativeMethods.output = {
                assertEquals(true, guard.get())
                "今天"
            }
            assertEquals("今天", formatter.format(originalMillis, binding))
            assertEquals(previous, guard.get())
            NativeMethods.output = {
                assertEquals(true, guard.get())
                error("native formatter")
            }
            assertNull(formatter.format(originalMillis, binding))
            assertEquals(previous, guard.get())
        }
        guard.remove()
    }

    @Test
    fun reflectionReplayReturnsNullForAReleasedContextOrAnUnknownEntry() {
        val formatter = formatter()
        val context = ContextWrapper(null)
        val released = MessageTimeNativeFormat.Binding(MessageTimeFormatProfile(0, emptyList()), context)
        val owner = released.javaClass.getDeclaredField("owner").apply { isAccessible = true }
                .get(released) as WeakReference<*>
        owner.clear()
        assertNull(formatter.format(originalMillis, released))
        assertNull(formatter.format(originalMillis,
                MessageTimeNativeFormat.Binding(MessageTimeFormatProfile(99, emptyList()), context)))
        assertTrue(NativeMethods.calls.isEmpty())
    }

    private fun formatter(): MessageTimeNativeFormat {
        val context = Context::class.java
        val time = Long::class.javaPrimitiveType!!
        val flag = Boolean::class.javaPrimitiveType!!
        val methods = listOf(NativeMethods::class.java.getDeclaredMethod("two", context, time),
                NativeMethods::class.java.getDeclaredMethod("three", context, time, flag),
                NativeMethods::class.java.getDeclaredMethod("four", context, time, flag, flag))
                .onEach { it.isAccessible = true }
        return MessageTimeNativeFormat::class.java.getDeclaredConstructor(List::class.java)
                .apply { isAccessible = true }.newInstance(methods)
    }

    private fun current(formatter: MessageTimeNativeFormat): MessageTimeCaptureStack.Capture? =
            (formatter.javaClass.getDeclaredField("capture").apply { isAccessible = true }
                    .get(formatter) as MessageTimeCaptureStack).current

    @Suppress("UNCHECKED_CAST")
    private fun replayGuard(formatter: MessageTimeNativeFormat): ThreadLocal<Boolean> =
            formatter.javaClass.getDeclaredField("replaying").apply { isAccessible = true }
                    .get(formatter) as ThreadLocal<Boolean>

    private fun record(capture: MessageTimeCaptureStack.Capture, context: Context,
                       profile: MessageTimeFormatProfile, text: String) {
        capture.hadCalls = true
        capture.contexts.add(context)
        capture.calls.add(MessageTimeFormatCall(originalMillis, text, profile))
    }

    data class Invocation(val context: Context, val millis: Long, val flags: List<Boolean>)

    object NativeMethods {
        val calls = ArrayList<Invocation>()
        var output: () -> CharSequence? = { "" }

        @JvmStatic
        fun two(context: Context, millis: Long): CharSequence? = invoke(context, millis, emptyList())

        @JvmStatic
        fun three(context: Context, millis: Long, flag: Boolean): CharSequence? = invoke(context, millis, listOf(flag))

        @JvmStatic
        fun four(context: Context, millis: Long, first: Boolean, second: Boolean): CharSequence? =
                invoke(context, millis, listOf(first, second))

        private fun invoke(context: Context, millis: Long, flags: List<Boolean>): CharSequence? {
            calls.add(Invocation(context, millis, flags))
            return output()
        }
    }
}
