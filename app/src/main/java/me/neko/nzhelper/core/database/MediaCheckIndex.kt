package me.neko.nzhelper.core.database

import java.security.MessageDigest

/** Only keep one media description per path and a digest per authenticated backup. */
internal class MediaCheckIndex(private val unversioned: Set<String> = emptySet()) {
    private val items = linkedMapOf<String, WebDavMedia>()
    private val owners = mutableMapOf<String, String>()
    private val digests = mutableMapOf<String, ByteArray>()
    private val ambiguous = mutableSetOf<String>()
    private val counts = mutableMapOf<MediaCheck, Int>()
    private var skipped = 0

    val entries get() = items.values.toList()

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun add(name: String, data: ByteArray, media: List<WebDavMedia>) {
        digests[name] = digest(data)
        for (entry in media) {
            val old = items[entry.path]
            if (old != null && !old.compatible(entry)) ambiguous.add(entry.path)
            if (old == null || old.size == 0L) {
                owners[entry.path] = name
                items[entry.path] = entry
            }
        }
    }

    fun skippedBackup() { skipped++ }
    fun conflict(item: WebDavMedia) = item.path in ambiguous

    // Image paths are shared across keys. An unreadable snapshot might own this image.
    fun canRepair(item: WebDavMedia) = !conflict(item) && (!item.photo || skipped == 0)

    fun unchanged(item: WebDavMedia, read: (String) -> ByteArray): Boolean {
        val owner = owners.getValue(item.path)
        fun same(name: String) = digest(read(name)).contentEquals(digests.getValue(name))
        if (!same(owner)) return false
        // Any snapshot could have been replaced with one claiming this image under a
        // different key. The directory listing cannot identify such edits without ETags.
        return !item.photo || unversioned.all { it == owner || (it in digests && same(it)) }
    }

    fun record(result: MediaCheck) {
        counts[result] = (counts[result] ?: 0) + 1
    }

    fun report(): String {
        fun count(result: MediaCheck) = counts[result] ?: 0
        return "已验证 ${count(MediaCheck.VERIFIED)}，仅云端可解密 ${count(MediaCheck.CLOUD_ONLY)}，" +
                "已修复 ${count(MediaCheck.REPAIRED)}，无法修复 ${count(MediaCheck.UNREPAIRABLE)}，" +
                "冲突 ${count(MediaCheck.CONFLICT)}，未检查 ${count(MediaCheck.UNCHECKED)}。" +
                "无法读取或解密的备份 $skipped 份"
    }
}
