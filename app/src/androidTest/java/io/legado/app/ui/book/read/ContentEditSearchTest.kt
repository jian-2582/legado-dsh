package io.legado.app.ui.book.read

import android.content.pm.ActivityInfo
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.text.style.BackgroundColorSpan
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.book.BookHelp
import io.legado.app.model.localBook.TextFile
import io.legado.app.utils.hideSoftInput
import io.legado.app.utils.defaultSharedPreferences
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ContentEditSearchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext.applicationContext
    private val id = UUID.randomUUID().toString()
    private val book = Book(
        bookUrl = "https://example.invalid/content-search/$id",
        origin = "https://example.invalid/source/$id",
        name = "Content search $id",
        author = "Fixture",
    )
    private val chapter = BookChapter(bookUrl = book.bookUrl, url = "${book.bookUrl}/0", title = "Chapter")
    private val content = "Alpha alpha ALPHA\na.b aXb\n" +
        (0 until 500).joinToString("\n") { "Line $it: editable chapter text for scrolling." }
    private var scenario: ActivityScenario<ContentEditActivity>? = null
    private val originalPlainText = context.defaultSharedPreferences.all["contentEditPlainText"] as? Boolean

    @Before
    fun setUp() {
        context.defaultSharedPreferences.edit().remove("contentEditPlainText").commit()
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(chapter)
        BookHelp.saveText(book, chapter, content)
        showEditor(book, "Content search")
        awaitEditor { it.viewModel.hasDraft && it.binding.contentView.text!!.contains("Line 499") }
    }

    @After
    fun tearDown() {
        scenario?.close()
        context.defaultSharedPreferences.edit().apply {
            originalPlainText?.let { putBoolean("contentEditPlainText", it) } ?: remove("contentEditPlainText")
        }.commit()
        BookHelp.delContent(book, chapter)
        appDb.bookDao.delete(book)
    }

    @Test
    fun editorFillsTheActivityWindowInsteadOfOpeningADialog() {
        onEditor { editor ->
            val activity = editor.requireActivity()
            val content = activity.findViewById<View>(android.R.id.content)
            assertFalse(activity.window.isFloating)
            assertSame(activity.window.decorView, editor.requireView().rootView)
            assertTrue(content.width > 0 && content.height > 0)
            assertEquals(content.width, editor.requireView().width)
            assertEquals(content.height, editor.requireView().height)
        }
    }

    @Test
    fun keyboardResizesThePageWithoutCoveringTheWritingTools() {
        var fullHeight = 0
        onEditor { fullHeight = it.requireView().height }
        onView(withId(R.id.content_view)).perform(click())
        awaitEditor { editor ->
            val page = editor.requireView()
            ViewCompat.getRootWindowInsets(page)?.isVisible(WindowInsetsCompat.Type.ime()) == true && page.height < fullHeight
        }
        onEditor { editor ->
            val ui = editor.binding
            val visible = Rect().also(ui.root::getWindowVisibleDisplayFrame)
            val tools = IntArray(2).also(ui.editorTools::getLocationOnScreen)
            assertTrue(ui.contentView.height > 0 && ui.editorTools.isVisible)
            assertTrue(tools[1] + ui.editorTools.height <= visible.bottom + 1)
        }
        onView(withId(R.id.content_view)).perform(closeSoftKeyboard())
        awaitEditor { it.requireView().height == fullHeight }
    }

    @Test
    fun plainTextEditsCopyAndColdRestorationKeepImageCodeInTheSavedDraft() {
        val image = "<img src=\"https://example.invalid/body.png\">"
        val bubble = """<img src="data:image/svg+xml;base64,QQ,{'style':'TEXT','click':'getDP(1)'}">"""
        val raw = "甲${image}乙${bubble}丙\n普通 <内容>"
        var edited = ""
        onEditor { editor ->
            val menu = editor.binding.toolBar.menu
            assertFalse(menu.findItem(R.id.menu_content_plain_text).isChecked)
            editor.viewModel.updateDraft(raw)
            assertEquals(raw, editor.binding.contentView.text.toString())
            assertTrue(menu.performIdentifierAction(R.id.menu_content_plain_text, 0))
            assertEquals("甲乙丙\n普通 <内容>", editor.binding.contentView.text.toString())
            assertEquals(raw, editor.viewModel.draftText)
            assertTrue(menu.performIdentifierAction(R.id.menu_copy_all, 0))
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            assertEquals("Content search\n甲乙丙\n普通 <内容>", clipboard.primaryClip!!.getItemAt(0).text.toString())
            editor.binding.contentView.text!!.replace(1, 2, "替换")
            edited = "甲${image}替换${bubble}丙\n普通 <内容>"
            assertEquals(edited, editor.viewModel.draftText)
            assertEquals("甲替换丙\n普通 <内容>", editor.binding.contentView.text.toString())
            assertTrue(menu.performIdentifierAction(R.id.menu_content_plain_text, 0))
            assertEquals(edited, editor.binding.contentView.text.toString())
            assertTrue(menu.performIdentifierAction(R.id.menu_copy_all, 0))
            assertEquals("Content search\n$edited", clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertTrue(menu.performIdentifierAction(R.id.menu_content_plain_text, 0))
            openSearch(editor)
            editor.binding.searchInput.setText("替换")
        }
        awaitCount("1/1")
        screenshot("content-plain-text-edited")
        // A new Fragment gets a new ViewModel: only its saved canonical draft can retain the tags.
        scenario!!.onActivity { activity ->
            val manager = activity.supportFragmentManager
            val previous = manager.findFragmentById(R.id.chapter_editor_host) as ContentEditFragment
            val state = manager.saveFragmentInstanceState(previous)
            val args = Bundle(previous.requireArguments())
            val restored = ContentEditFragment().apply {
                arguments = args
                setInitialSavedState(state)
            }
            manager.beginTransaction().replace(R.id.chapter_editor_host, restored).commitNow()
        }
        awaitCount("1/1")
        onEditor {
            assertEquals(edited, it.viewModel.draftText)
            assertTrue(it.viewModel.hasChanges)
            assertTrue(it.binding.toolBar.menu.findItem(R.id.menu_content_plain_text).isChecked)
            assertEquals("甲替换丙\n普通 <内容>", it.binding.contentView.text.toString())
        }
        scenario!!.recreate()
        awaitCount("1/1")
        onEditor {
            assertEquals(edited, it.viewModel.draftText)
            assertTrue(it.binding.toolBar.menu.performIdentifierAction(R.id.menu_save, 0))
        }
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (BookHelp.getContent(book, chapter) != edited && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(25)
        assertEquals(edited, BookHelp.getContent(book, chapter))
        assertTrue(context.defaultSharedPreferences.getBoolean("contentEditPlainText", false))
    }

    @Test
    fun hiddenImageCaretStaysCollapsedWhenSwitchingAndRestoringRawMode() {
        val image = "<img src=\"https://example.invalid/body.png\">"
        val raw = "甲${image}乙"
        onEditor {
            val ui = it.binding
            it.viewModel.updateDraft(raw)
            ui.toolBar.menu.performIdentifierAction(R.id.menu_content_plain_text, 0)
            ui.contentView.setSelection(1)
            ui.toolBar.menu.performIdentifierAction(R.id.menu_content_plain_text, 0)
            assertEquals(1 + image.length, ui.contentView.selectionStart)
            assertEquals(ui.contentView.selectionStart, ui.contentView.selectionEnd)
            ui.contentView.text!!.replace(ui.contentView.selectionStart, ui.contentView.selectionEnd, "新")
            assertEquals("甲${image}新乙", it.viewModel.draftText)
            it.viewModel.updateDraft(raw)
            ui.toolBar.menu.performIdentifierAction(R.id.menu_content_plain_text, 0)
            ui.contentView.setSelection(1)
        }
        // A preference change while the view is being recreated must not expand the saved caret.
        context.defaultSharedPreferences.edit().putBoolean("contentEditPlainText", false).commit()
        scenario!!.recreate()
        onEditor {
            val edit = it.binding.contentView
            assertEquals(raw, edit.text.toString())
            assertEquals(1 + image.length, edit.selectionStart)
            assertEquals(edit.selectionStart, edit.selectionEnd)
            edit.text!!.replace(edit.selectionStart, edit.selectionEnd, "新")
            assertEquals("甲${image}新乙", it.viewModel.draftText)
        }
    }

    @Test
    fun failedRestorePreservesCachedChapterDraftAndSearch() {
        onEditor {
            it.binding.contentView.text!!.append("\nunique edited tail")
            openSearch(it)
            it.binding.searchInput.setText("unique edited tail")
        }
        awaitCount("1/1")
        onEditor { it.binding.toolBar.menu.performIdentifierAction(R.id.menu_reset, 0) }
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        awaitEditor { it.viewModel.ready && it.binding.errorText.isVisible }
        assertEquals(content, BookHelp.getContent(book, chapter))
        onEditor {
            assertTrue(it.viewModel.draftText!!.endsWith("unique edited tail"))
            assertEquals("1/1", it.binding.searchCount.text.toString())
            it.viewModel.updateDraft("pending needle")
            it.binding.searchInput.setText("needle")
            it.viewModel.updateDraft("short")
        }
        awaitEditor(stableMillis = 300) { it.binding.searchCount.text.toString() == "0/0" }
        onEditor {
            assertFalse(it.binding.btnSearchNext.isEnabled)
            assertEquals("short", it.binding.contentView.text.toString())
        }
    }

    @Test
    fun literalRegexCaseAndCircularNavigationDoNotEditTheDraft() {
        var original = ""
        onEditor {
            original = it.binding.contentView.text.toString()
            assertFalse(it.viewModel.hasChanges)
            openSearch(it)
            it.binding.searchInput.setText("alpha")
        }
        awaitCount("1/3")
        onEditor { it.binding.btnSearchNext.performClick() }
        awaitCount("2/3")
        onEditor { it.binding.btnSearchNext.performClick() }
        awaitCount("3/3")
        onEditor { it.binding.btnSearchNext.performClick() }
        awaitCount("1/3")
        onEditor { it.binding.btnSearchPrev.performClick() }
        awaitCount("3/3")
        onEditor {
            it.binding.contentView.setSelection(0)
            it.binding.searchMatchCase.isChecked = true
        }
        awaitCount("1/1")
        onEditor { it.binding.searchInput.setText("a.b") }
        awaitCount("1/1")
        onEditor { it.binding.searchRegex.isChecked = true }
        awaitCount("1/2")
        onEditor { it.binding.searchInput.setText("[") }
        awaitEditor { it.binding.searchInput.error != null }
        onEditor {
            assertFalse(it.binding.btnSearchNext.isEnabled)
            assertEquals("0/0", it.binding.searchCount.text.toString())
            it.binding.searchInput.setText("(?=Alpha)")
        }
        awaitCount("1/1")
        onEditor {
            assertEquals(it.binding.contentView.selectionStart, it.binding.contentView.selectionEnd)
            assertEquals(original, it.binding.contentView.text.toString())
            assertFalse(it.viewModel.hasChanges)
        }
    }

    @Test
    fun editsRefreshMatchesWithoutMovingSelectionAndSaveTheActualDraft() {
        onEditor {
            openSearch(it)
            it.binding.searchInput.setText("alpha")
        }
        awaitCount("1/3")
        var selection = 0
        var scrollY = 0
        var edited = ""
        onEditor {
            it.binding.contentView.text!!.insert(0, "Alpha ")
            selection = it.binding.contentView.selectionStart
            scrollY = it.binding.contentView.scrollY
            edited = it.binding.contentView.text.toString()
        }
        awaitEditor { it.binding.searchCount.text.toString().endsWith("/4") }
        onEditor {
            assertEquals(selection, it.binding.contentView.selectionStart)
            assertEquals(scrollY, it.binding.contentView.scrollY)
            assertEquals(edited, it.viewModel.draftText)
            assertTrue(it.viewModel.hasChanges)
            assertTrue(it.binding.toolBar.menu.performIdentifierAction(R.id.menu_save, 0))
        }
        val deadline = SystemClock.uptimeMillis() + 10000
        while (BookHelp.getContent(book, chapter) != edited && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
        }
        assertEquals(edited, BookHelp.getContent(book, chapter))
    }

    @Test
    fun positionBarDragsTextWithoutMovingCaretAndUpdatesAfterEdits() {
        awaitEditor { it.binding.positionBar.isEnabled }
        var caret = 0
        var x = 0f
        var startY = 0f
        var endY = 0f
        onEditor {
            val ui = it.binding
            assertFalse(ui.searchBar.isVisible)
            caret = ui.contentView.selectionStart
            val location = IntArray(2)
            ui.positionBarContainer.getLocationOnScreen(location)
            x = location[0] + ui.positionBarContainer.width / 2f
            startY = location[1] + ui.positionBarContainer.height * 0.1f
            endY = location[1] + ui.positionBarContainer.height * 0.85f
        }
        val down = SystemClock.uptimeMillis()
        listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP).forEachIndexed { index, action ->
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x,
                if (index == 0) startY else endY, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
        awaitEditor { it.binding.positionBar.progress > 6500 }
        onEditor {
            assertEquals(caret, it.binding.contentView.selectionStart)
            assertTrue(it.binding.contentView.scrollY > 0)
            it.binding.contentView.text!!.append("\n" + "More text\n".repeat(500))
        }
        instrumentation.waitForIdleSync()
        onEditor {
            val ui = it.binding
            val max = ui.contentView.layout.height + ui.contentView.totalPaddingTop +
                ui.contentView.totalPaddingBottom - ui.contentView.height
            val expected = (ui.contentView.scrollY.coerceIn(0, max) * 10000L / max).toInt()
            assertEquals(expected, ui.positionBar.progress)
            ui.contentView.setText("Short text")
        }
        awaitEditor { !it.binding.positionBar.isEnabled && it.binding.positionBar.progress == 0 }
        onEditor { it.binding.contentView.text!!.append("\n" + "More text\n".repeat(500)) }
        awaitEditor { it.binding.positionBar.isEnabled }
        onEditor { it.binding.contentView.text!!.clear() }
        awaitEditor { !it.binding.positionBar.isEnabled && it.binding.positionBar.progress == 0 }
    }

    @Test
    fun recreationRetainsSearchDraftAndPositionWithPortraitAndLandscapeScreenshots() {
        onEditor {
            it.binding.contentView.text!!.insert(0, "Edited draft\n")
            openSearch(it)
            it.binding.searchRegex.isChecked = true
            it.binding.searchMatchCase.isChecked = true
            it.binding.searchInput.setText("Line 220:")
        }
        awaitCount("1/1")
        instrumentation.waitForIdleSync()
        var edited = ""
        var scrollY = 0
        onEditor {
            edited = it.binding.contentView.text.toString()
            scrollY = it.binding.contentView.scrollY
            assertTrue(scrollY > 0)
        }
        screenshot("content-search-portrait")
        scenario!!.recreate()
        awaitCount("1/1")
        onEditor {
            assertEquals(edited, it.binding.contentView.text.toString())
            assertTrue(it.viewModel.hasChanges)
            assertTrue(it.binding.searchRegex.isChecked)
            assertTrue(it.binding.searchMatchCase.isChecked)
            assertEquals("Line 220:", it.binding.searchInput.text.toString())
            assertTrue("Restored scroll position", abs(scrollY - it.binding.contentView.scrollY) <= 6)
            val text = it.binding.contentView.text!!
            assertEquals(1, text.getSpans(0, text.length, BackgroundColorSpan::class.java).size)
        }
        scenario!!.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        awaitEditor(stableMillis = 300) {
            it.binding.root.width > it.binding.root.height &&
                it.binding.searchCount.text.toString() == "1/1"
        }
        onEditor {
            val ui = it.binding
            assertTrue(ui.contentView.height > 0)
            assertTrue(ui.searchInput.width > 0)
            val bar = IntArray(2).also(ui.searchBar::getLocationOnScreen)
            val editor = IntArray(2).also(ui.contentView::getLocationOnScreen)
            assertTrue(bar[1] + ui.searchBar.height <= editor[1])
            assertTrue(ui.contentView.right <= ui.positionBarContainer.left)
            assertEquals(edited, ui.contentView.text.toString())
        }
        screenshot("content-search-landscape")
    }

    @Test
    fun replaceAllRequiresConfirmationAndUndoRestoresImageMarkup() {
        val img = "<img src=\"a\">"
        val raw = "甲${img}乙，甲乙。"
        onEditor {
            it.viewModel.updateDraft(raw)
            it.binding.plainTextToggle.performClick()
            openSearch(it)
            it.binding.btnOptions.performClick()
            it.binding.searchInput.setText("甲乙")
            it.binding.replaceInput.setText("新")
        }
        awaitCount("1/2")
        onEditor { it.binding.btnReplaceAll.performClick() }
        onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
        onEditor {
            assertEquals(raw, it.viewModel.draftText)
            it.binding.btnReplaceAll.performClick()
        }
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        awaitCount("0/0")
        onEditor {
            assertEquals("新${img}，新。", it.viewModel.draftText)
            it.binding.btnCloseSearch.performClick()
            it.binding.btnUndo.performClick()
            assertEquals(raw, it.viewModel.draftText)
            it.binding.btnRedo.performClick()
            assertEquals("新${img}，新。", it.viewModel.draftText)
        }
        assertEquals(content, BookHelp.getContent(book, chapter))
    }

    @Test
    fun discardingAfterRenamingDoesNotWriteTitleOrBody() {
        onEditor {
            it.binding.contentView.text!!.append("unsaved")
            it.binding.toolBar.menu.performIdentifierAction(R.id.menu_chapter_rename, 0)
        }
        onView(withId(R.id.edit_view)).inRoot(isDialog()).perform(replaceText("New chapter title"), closeSoftKeyboard())
        onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
        onEditor { assertEquals("New chapter title", it.binding.toolBar.title) }
        pressBack()
        onView(withId(android.R.id.button3)).inRoot(isDialog()).perform(click())
        onEditor { assertTrue(it.viewModel.hasChanges) }
        pressBack()
        onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
        instrumentation.waitForIdleSync()
        val deadline = SystemClock.uptimeMillis() + 5000
        while (scenario!!.state != Lifecycle.State.DESTROYED && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(25)
        assertEquals(Lifecycle.State.DESTROYED, scenario!!.state)
        assertEquals(chapter.title, appDb.bookChapterDao.getChapter(book.bookUrl, 0)?.title)
        assertEquals(content, BookHelp.getContent(book, chapter))
    }

    @Test
    fun emptyBodyAndExternalEditFailWithoutClosingOrOverwriting() {
        onEditor {
            it.binding.contentView.text!!.clear()
            it.binding.toolBar.menu.performIdentifierAction(R.id.menu_save, 0)
            assertEquals(context.getString(R.string.chapter_edit_empty), it.binding.errorText.text)
            it.binding.contentView.setText("my draft")
        }
        BookHelp.saveText(book, chapter, "a newer version")
        onEditor { it.binding.toolBar.menu.performIdentifierAction(R.id.menu_save, 0) }
        awaitEditor { it.viewModel.ready && it.binding.errorText.isVisible }
        onEditor { assertEquals("my draft", it.binding.contentView.text.toString()) }
        assertEquals("a newer version", BookHelp.getContent(book, chapter))
    }

    @Test
    fun titleOnlySaveMovesCacheWithoutChangingBytesOrReversalMarker() {
        val dir = File(BookHelp.cachePath, book.getFolderName())
        val oldFile = File(dir, chapter.getFileName())
        assertTrue(BookHelp.reverseContent(book, chapter))
        val bytes = oldFile.readBytes()
        showEditor(book, chapter.title)
        awaitEditor { it.viewModel.ready }
        onEditor {
            it.viewModel.rename("Renamed chapter")
            assertFalse(it.viewModel.bodyChanged)
            it.binding.toolBar.menu.performIdentifierAction(R.id.menu_save, 0)
        }
        val deadline = SystemClock.uptimeMillis() + 15_000
        var saved = appDb.bookChapterDao.getChapter(book.bookUrl, 0)!!
        while (saved.title != "Renamed chapter" && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(30)
            saved = appDb.bookChapterDao.getChapter(book.bookUrl, 0)!!
        }
        assertEquals("Renamed chapter", saved.title)
        assertFalse(oldFile.exists())
        assertArrayEquals(bytes, File(dir, saved.getFileName()).readBytes())
        assertTrue(BookHelp.isContentReversed(book, saved))
    }

    @Test
    fun localRestoreCanBeUndoneWithoutWritingTheBookOrItsCache() {
        val source = File.createTempFile("editor-", ".txt", context.cacheDir)
        val original = "文件原文。\n第二段。"
        source.writeText(original)
        val local = Book(bookUrl = source.absolutePath, originName = source.name, name = source.name,
            charset = "UTF-8", type = BookType.local or BookType.text, totalChapterNum = 1)
        val part = BookChapter(bookUrl = local.bookUrl, url = "part", title = "本地章",
            start = 0L, end = source.length())
        try {
            appDb.bookDao.insert(local)
            appDb.bookChapterDao.insert(part)
            BookHelp.saveText(local, part, "已保存的修订")
            showEditor(local, part.title)
            awaitEditor { it.viewModel.ready && it.viewModel.draftText == "已保存的修订" }
            onEditor {
                it.binding.contentView.setText("手头的草稿")
                it.binding.toolBar.menu.performIdentifierAction(R.id.menu_reset, 0)
            }
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            awaitEditor { it.viewModel.ready && it.viewModel.draftText == original }
            onEditor {
                it.binding.btnUndo.performClick()
                assertEquals("手头的草稿", it.viewModel.draftText)
                it.binding.btnRedo.performClick()
                assertEquals(original, it.viewModel.draftText)
            }
            assertEquals("已保存的修订", BookHelp.getContent(local, part))
            assertEquals(original, source.readText())
        } finally {
            BookHelp.delContent(local, part)
            appDb.bookDao.delete(local)
            TextFile.clear()
            source.delete()
        }
    }

    private fun showEditor(target: Book, title: String) {
        scenario?.close()
        scenario = ActivityScenario.launch<ContentEditActivity>(ContentEditActivity.createIntent(
            context, ContentEditTarget(target.bookUrl, 0, 0), title
        )).also { launched ->
            launched.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        }
    }

    private fun openSearch(editor: ContentEditFragment) {
        assertTrue(editor.binding.toolBar.menu.performIdentifierAction(R.id.menu_search, 0))
        editor.binding.searchInput.hideSoftInput()
    }

    private fun onEditor(action: (ContentEditFragment) -> Unit) {
        scenario!!.onActivity {
            action(it.supportFragmentManager.findFragmentById(R.id.chapter_editor_host) as ContentEditFragment)
        }
    }

    private fun awaitCount(count: String) = awaitEditor { it.binding.searchCount.text.toString() == count }

    private fun awaitEditor(stableMillis: Long = 0, condition: (ContentEditFragment) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15000
        var satisfiedSince: Long? = null
        do {
            var satisfied = false
            scenario!!.onActivity {
                val editor = it.supportFragmentManager.findFragmentById(R.id.chapter_editor_host) as? ContentEditFragment
                if (editor?.view != null) satisfied = condition(editor)
            }
            if (satisfied) {
                val now = SystemClock.uptimeMillis()
                if (satisfiedSince == null) satisfiedSince = now
                if (now - satisfiedSince >= stableMillis) return
            } else {
                satisfiedSince = null
            }
            SystemClock.sleep(50)
        } while (SystemClock.uptimeMillis() < deadline)
        var state = ""
        onEditor { state = "count=${it.binding.searchCount.text}, error=${it.binding.searchInput.error}, " +
            "length=${it.binding.contentView.length()}, scroll=${it.binding.contentView.scrollY}, " +
            "bar=${it.binding.positionBar.progress}, enabled=${it.binding.positionBar.isEnabled}" }
        throw AssertionError("Timed out: $state")
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
}
