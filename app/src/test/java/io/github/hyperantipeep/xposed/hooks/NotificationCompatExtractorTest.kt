package io.github.hyperantipeep.xposed.hooks

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationCompatExtractorTest {

    // Simulated Android 15 NotificationEntry shape
    private class FakeNotificationEntry(
        @Suppress("unused") val mKey: String,
        @Suppress("unused") val mPackageName: String,
        @Suppress("unused") val row: Any? = null,
    )

    // Simulated Android 16 / 17 EntryAdapter shape (no mSbn field, getter-only)
    private class FakeEntryAdapter(
        private val notifKey: String,
        private val pkg: String,
    ) {
        @Suppress("unused")
        fun getKey(): String = notifKey

        @Suppress("unused")
        fun getPackageName(): String = pkg
    }

    // Simulated obfuscated R8 carrier where field name is mangled to "a" holding a notification key
    private class FakeObfuscatedNotificationEntry(
        @Suppress("unused") private val a: String,
    )

    // Simulated HeadsUpEntry wrapping an EntryAdapter
    private class FakeHeadsUpEntry(
        @Suppress("unused") val mEntryAdapter: FakeEntryAdapter,
    )

    @Test
    fun extractsPackageKeyUserIdAndRowAcrossAndroid15And16Shapes() {
        val fakeRow = Any()
        val legacyEntry = FakeNotificationEntry(
            mKey = "0|com.tencent.mm|101|null|10234",
            mPackageName = "com.tencent.mm",
            row = fakeRow,
        )
        assertEquals("com.tencent.mm", NotificationCompatExtractor.extractPackageName(legacyEntry))
        assertEquals("0|com.tencent.mm|101|null|10234", NotificationCompatExtractor.extractKey(legacyEntry))
        assertEquals(0, NotificationCompatExtractor.extractUserId(legacyEntry))
        assertSame(fakeRow, NotificationCompatExtractor.extractRow(legacyEntry))

        val adapter = FakeEntryAdapter(
            notifKey = "999|com.eg.android.AlipayGphone|7|tag|99910200",
            pkg = "com.eg.android.AlipayGphone",
        )
        assertEquals("com.eg.android.AlipayGphone", NotificationCompatExtractor.extractPackageName(adapter))
        assertEquals(999, NotificationCompatExtractor.extractUserId(adapter))

        val headsUp = FakeHeadsUpEntry(adapter)
        assertSame(adapter, NotificationCompatExtractor.unwrapEntry(headsUp))
        assertEquals("com.eg.android.AlipayGphone", NotificationCompatExtractor.extractPackageName(headsUp))
        assertEquals("999|com.eg.android.AlipayGphone|7|tag|99910200", NotificationCompatExtractor.extractKey(headsUp))
    }

    @Test
    fun fallsBackToKeyParsingOnObfuscatedCarriersAndRawArgs() {
        val obfuscated = FakeObfuscatedNotificationEntry("0|com.tencent.mobileqq|55|null|10150")
        assertEquals("com.tencent.mobileqq", NotificationCompatExtractor.extractPackageName(obfuscated))
        assertEquals("0|com.tencent.mobileqq|55|null|10150", NotificationCompatExtractor.extractKey(obfuscated))

        val fromArgs = NotificationCompatExtractor.extractPackageFromArgs(
            arrayOf<Any>(true, 42, "0|com.whatsapp|12|null|10210"),
        )
        assertEquals("com.whatsapp", fromArgs)
    }

    // Mirrors HyperOS 3 NotificationEntry's exact alphabetical field layout where mRowController
    // and modalRow precede the live ExpandableNotificationRow `row` field.
    private class FakeExpandableNotificationRowController
    private class FakeExpandableNotificationRow
    private class FakeHyperOsNotificationEntry(
        @Suppress("unused") val mKey: String,
        @Suppress("unused") val mRowController: FakeExpandableNotificationRowController,
        @Suppress("unused") val modalRow: FakeExpandableNotificationRow,
        @Suppress("unused") val row: FakeExpandableNotificationRow,
    )

    @Test
    fun extractRowIgnoresRowControllerAndModalRowShadowing() {
        val controller = FakeExpandableNotificationRowController()
        val modal = FakeExpandableNotificationRow()
        val liveRow = FakeExpandableNotificationRow()
        val entry = FakeHyperOsNotificationEntry(
            mKey = "0|com.tencent.mobileqq|513|null|10270",
            mRowController = controller,
            modalRow = modal,
            row = liveRow,
        )
        assertSame(liveRow, NotificationCompatExtractor.extractRow(entry))
    }

    @Test
    fun validatesPackageNamesAndRejectsNoise() {
        assertTrue(NotificationCompatExtractor.isValidPackageName("android"))
        assertTrue(NotificationCompatExtractor.isValidPackageName("com.tencent.mm"))
        assertFalse(NotificationCompatExtractor.isValidPackageName(""))
        assertFalse(NotificationCompatExtractor.isValidPackageName("not_a_package"))
        assertFalse(NotificationCompatExtractor.isValidPackageName(".bad.pkg"))
        assertFalse(NotificationCompatExtractor.isValidPackageName("bad..pkg"))
        assertNull(NotificationCompatExtractor.parsePackageFromNotificationKey("invalid_key_format"))
        assertNull(NotificationCompatExtractor.parsePackageFromNotificationKey("abc|com.tencent.mm|1"))
    }

    // Mirrors HyperOS 3 NotificationEntry (sensitivity flags directly on entry)
    private class FakeOs3NotificationEntry(
        @Suppress("unused") var hideSensitiveByAON: Boolean = false,
        @Suppress("unused") var hideSensitiveByAppLock: Boolean = false,
    )

    // Mirrors HyperOS 4 ExpandedNotification + NotificationEntry (flags migrated to entry.mSbn)
    private class FakeOs4ExpandedNotification(
        @Suppress("unused") var hideSensitiveByAON: Boolean = false,
        @Suppress("unused") var hideSensitiveByAppLock: Boolean = false,
    )

    private class FakeOs4NotificationEntry(
        @Suppress("unused") val mKey: String,
        @Suppress("unused") val mSbn: FakeOs4ExpandedNotification,
    )

    private class FakeOs4HeadsUpEntry(
        @Suppress("unused") val mEntry: FakeOs4NotificationEntry,
    )

    private class FakeHybridNotificationEntry(
        @Suppress("unused") var hideSensitiveByAON: Boolean = false,
        @Suppress("unused") val mSbn: FakeOs4ExpandedNotification,
    )

    @Test
    fun setAndGetSensitiveFlagsAcrossOs3Os4AndHybridShapes() {
        val os3 = FakeOs3NotificationEntry()
        assertEquals(false, NotificationCompatExtractor.getSensitiveFlag(os3, "hideSensitiveByAON"))
        assertTrue(NotificationCompatExtractor.setSensitiveFlag(os3, "hideSensitiveByAON", true))
        assertTrue(NotificationCompatExtractor.setSensitiveFlag(os3, "hideSensitiveByAppLock", true))
        assertTrue(os3.hideSensitiveByAON)
        assertTrue(os3.hideSensitiveByAppLock)
        assertEquals(true, NotificationCompatExtractor.getSensitiveFlag(os3, "hideSensitiveByAON"))
        assertEquals(true, NotificationCompatExtractor.getSensitiveFlag(os3, "hideSensitiveByAppLock"))

        val os4Sbn = FakeOs4ExpandedNotification()
        val os4Entry = FakeOs4NotificationEntry("0|com.tencent.mm|101|null|10234", os4Sbn)
        assertEquals(false, NotificationCompatExtractor.getSensitiveFlag(os4Entry, "hideSensitiveByAON"))
        assertTrue(NotificationCompatExtractor.setSensitiveFlag(os4Entry, "hideSensitiveByAON", true))
        assertTrue(NotificationCompatExtractor.setSensitiveFlag(os4Entry, "hideSensitiveByAppLock", true))
        assertTrue(os4Sbn.hideSensitiveByAON)
        assertTrue(os4Sbn.hideSensitiveByAppLock)
        assertEquals(true, NotificationCompatExtractor.getSensitiveFlag(os4Entry, "hideSensitiveByAON"))

        // Also works when wrapped inside HeadsUpEntry
        val os4HeadsUp = FakeOs4HeadsUpEntry(os4Entry)
        assertTrue(NotificationCompatExtractor.setSensitiveFlag(os4HeadsUp, "hideSensitiveByAON", false))
        assertFalse(os4Sbn.hideSensitiveByAON)
        assertEquals(false, NotificationCompatExtractor.getSensitiveFlag(os4HeadsUp, "hideSensitiveByAON"))

        // Hybrid shape writes to both entry and mSbn so neither carrier goes stale
        val hybridSbn = FakeOs4ExpandedNotification()
        val hybrid = FakeHybridNotificationEntry(mSbn = hybridSbn)
        assertTrue(NotificationCompatExtractor.setSensitiveFlag(hybrid, "hideSensitiveByAON", true))
        assertTrue(hybrid.hideSensitiveByAON)
        assertTrue(hybridSbn.hideSensitiveByAON)

        // Unknown flag returns false / null cleanly
        assertFalse(NotificationCompatExtractor.setSensitiveFlag(os4Entry, "nonExistentFlag", true))
        assertNull(NotificationCompatExtractor.getSensitiveFlag(os4Entry, "nonExistentFlag"))
    }

    private class FakeOs3Coordinator(
        @Suppress("unused") val context: Context,
    )

    private class FakeOs3MContextCoordinator(
        @Suppress("unused") val mContext: Context,
    )

    private class FakeSensitiveContentCoordinatorInjectorImpl(
        @Suppress("unused") val context: Context,
    )

    private class FakeOs4Coordinator(
        @Suppress("unused") val sensitiveContentCoordinatorInjector: FakeSensitiveContentCoordinatorInjectorImpl,
    )

    private class FakeObfuscatedInjectorCoordinator(
        @Suppress("unused") val a: FakeSensitiveContentCoordinatorInjectorImpl,
    )

    // Mirrors HyperOS 4 HeadsUpCoordinator$PostedEntry passed into bindForAsyncHeadsUp
    private class FakeHeadsUpPostedEntry(
        @Suppress("unused") val entry: FakeOs4NotificationEntry,
        @Suppress("unused") val key: String,
    )

    @Test
    fun extractsCoordinatorContextAcrossOs3AndOs4InjectorShapes() {
        val ctx = ContextWrapper(null)
        assertSame(ctx, NotificationCompatExtractor.extractCoordinatorContext(FakeOs3Coordinator(ctx)))
        assertSame(ctx, NotificationCompatExtractor.extractCoordinatorContext(FakeOs3MContextCoordinator(ctx)))

        val injector = FakeSensitiveContentCoordinatorInjectorImpl(ctx)
        assertSame(ctx, NotificationCompatExtractor.extractCoordinatorContext(FakeOs4Coordinator(injector)))
        assertSame(ctx, NotificationCompatExtractor.extractCoordinatorContext(FakeObfuscatedInjectorCoordinator(injector)))
        assertNull(NotificationCompatExtractor.extractCoordinatorContext(Any()))
    }

    @Test
    fun unwrapsOs4PostedEntryAndHeadsUpEntry() {
        val sbn = FakeOs4ExpandedNotification()
        val notifEntry = FakeOs4NotificationEntry("0|com.tencent.mm|777|null|10234", sbn)
        val postedEntry = FakeHeadsUpPostedEntry(notifEntry, "0|com.tencent.mm|777|null|10234")
        val headsUpEntry = FakeOs4HeadsUpEntry(notifEntry)

        assertSame(notifEntry, NotificationCompatExtractor.unwrapEntry(postedEntry))
        assertEquals("com.tencent.mm", NotificationCompatExtractor.extractPackageName(postedEntry))
        assertEquals("0|com.tencent.mm|777|null|10234", NotificationCompatExtractor.extractKey(postedEntry))

        assertSame(notifEntry, NotificationCompatExtractor.unwrapEntry(headsUpEntry))
        assertEquals("com.tencent.mm", NotificationCompatExtractor.extractPackageName(headsUpEntry))
        assertEquals("0|com.tencent.mm|777|null|10234", NotificationCompatExtractor.extractKey(headsUpEntry))
    }
}
