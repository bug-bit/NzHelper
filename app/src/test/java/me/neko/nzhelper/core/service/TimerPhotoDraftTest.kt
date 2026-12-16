package me.neko.nzhelper.core.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.util.SessionPhotoManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TimerPhotoDraftTest {
    @get:Rule val temp = TemporaryFolder()
    private val discarded = mutableListOf<String>()
    private val draft = TimerPhotoDraft { discarded.addAll(it) }

    @Test
    fun cancelledShotDeletesTemporaryFileAndKeepsEarlierPhotos() = runBlocking {
        val first = SessionPhoto("first")
        assertTrue(draft.beginCapture(temp.newFile()))
        draft.finishCapture(true) { first }
        val cancelled = temp.newFile()
        assertTrue(draft.beginCapture(cancelled))
        draft.finishCapture(false) { error("Cancelled shots must not be imported") }
        assertFalse(cancelled.exists())
        assertEquals(listOf(first), draft.state.value.photos)
        assertTrue(draft.state.value.canCapture)
    }

    @Test
    fun busyUntilImportFinishesAndFailedImportCanBeRetried() = runBlocking {
        val file = temp.newFile()
        assertTrue(draft.beginCapture(file))
        assertFalse(draft.beginCapture(temp.newFile()))
        val result = CompletableDeferred<SessionPhoto?>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            draft.finishCapture(true) {
                assertEquals(file, it)
                result.await()
            }
        }
        assertTrue(draft.state.value.busy)
        assertFalse(draft.beginCapture(temp.newFile()))
        result.complete(null)
        job.join()
        assertTrue(draft.state.value.canCapture)
        assertTrue(draft.state.value.photos.isEmpty())
    }

    @Test
    fun acceptsShotsInOrderUpToLimitAndStartsNextTimerEmpty() = runBlocking {
        val photos = List(SessionPhotoManager.MAX_PHOTOS_PER_SESSION) { SessionPhoto("shot-$it") }
        for (photo in photos) {
            assertTrue(draft.beginCapture(temp.newFile()))
            draft.finishCapture(true) { photo }
        }
        assertFalse(draft.beginCapture(temp.newFile()))
        val snapshot = draft.state.value.photos
        draft.clear()
        assertEquals(photos.map { it.id }, discarded)
        assertEquals(photos, snapshot)
        assertTrue(draft.state.value.photos.isEmpty())
        assertTrue(draft.state.value.canCapture)
    }

    @Test
    fun removingFromFullDraftFreesSlotAndPreservesOrderForSaving() = runBlocking {
        val photos = List(SessionPhotoManager.MAX_PHOTOS_PER_SESSION) { SessionPhoto("shot-$it") }
        for (photo in photos) {
            assertTrue(draft.beginCapture(temp.newFile()))
            draft.finishCapture(true) { photo }
        }
        val removed = photos[1]
        draft.removePhoto(removed.id)
        draft.removePhoto(removed.id)
        assertTrue(draft.state.value.canCapture)
        assertTrue(draft.beginCapture(temp.newFile()))
        val replacement = SessionPhoto("replacement")
        draft.finishCapture(true) { replacement }
        val kept = photos - removed + replacement
        assertEquals(kept, draft.state.value.photos)
        draft.clear(savedIds = kept.map { it.id })
        assertEquals(listOf(removed.id), discarded)
    }

    @Test
    fun removingLastShotEmptiesDraftAndDoesNotDiscardItAgainOnReset() = runBlocking {
        assertTrue(draft.beginCapture(temp.newFile()))
        draft.finishCapture(true) { SessionPhoto("last") }
        draft.removePhoto("last")
        assertTrue(draft.state.value.photos.isEmpty())
        assertTrue(draft.state.value.canCapture)
        draft.clear()
        assertEquals(listOf("last"), discarded)
    }

    @Test
    fun savingOnlyDiscardsShotsRemovedFromTheForm() = runBlocking {
        for (id in listOf("kept", "removed")) {
            assertTrue(draft.beginCapture(temp.newFile()))
            draft.finishCapture(true) { SessionPhoto(id) }
        }
        draft.clear(savedIds = listOf("kept", "from-gallery"))
        assertEquals(listOf("removed"), discarded)
        assertTrue(draft.state.value.photos.isEmpty())
    }

    @Test
    fun importFinishingAfterResetDoesNotChangeNewCapture() = runBlocking {
        val result = CompletableDeferred<SessionPhoto>()
        assertTrue(draft.beginCapture(temp.newFile()))
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            draft.finishCapture(true) { result.await() }
        }
        draft.clear()
        assertTrue(draft.beginCapture(temp.newFile()))
        result.complete(SessionPhoto("late"))
        job.join()
        assertEquals(listOf("late"), discarded)
        assertTrue(draft.state.value.busy)
        draft.finishCapture(true) { SessionPhoto("new") }
        assertEquals(listOf(SessionPhoto("new")), draft.state.value.photos)
    }

    @Test
    fun resetDiscardsPendingCameraOutputAndIgnoresLateResult() = runBlocking {
        val file = temp.newFile()
        assertTrue(draft.beginCapture(file))
        draft.clear()
        draft.finishCapture(true) { error("Stale result must not be imported") }
        assertFalse(file.exists())
        assertTrue(draft.state.value.canCapture)
        assertTrue(draft.state.value.photos.isEmpty())
    }
}
