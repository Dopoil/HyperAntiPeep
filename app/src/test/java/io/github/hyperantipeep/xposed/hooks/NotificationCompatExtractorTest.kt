package io.github.hyperantipeep.xposed.hooks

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
}
