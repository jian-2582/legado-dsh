package io.legado.app.ui.book.read

import android.os.Bundle
import android.text.NoCopySpan
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.core.widget.doBeforeTextChanged
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseFragment
import io.legado.app.databinding.FragmentContentEditBinding
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.lib.theme.getToolbarTextColor
import io.legado.app.lib.theme.primaryColor
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.applyTint
import io.legado.app.utils.dpToPx
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.hideSoftInput
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.sendToClip
import io.legado.app.utils.showSoftInput
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.Default
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.regex.PatternSyntaxException

class ContentEditFragment : BaseFragment(R.layout.fragment_content_edit) {
    companion object {
        private const val PREF_PLAIN_TEXT = "contentEditPlainText"
        private const val STATE_SEARCH_QUERY = "contentSearchQuery"
        private const val STATE_SEARCH_VISIBLE = "contentSearchVisible"
        private const val STATE_SEARCH_REGEX = "contentSearchRegex"
        private const val STATE_SEARCH_CASE = "contentSearchCase"
        private const val STATE_SEARCH_ANCHOR = "contentSearchAnchor"
        private const val STATE_REPLACEMENT = "replacement"
    }

    val binding by viewBinding(FragmentContentEditBinding::bind)
    internal val viewModel by viewModels<ChapterEditViewModel>()
    private val editTarget by lazy {
        ContentEditTarget(requireArguments().getString("bookUrl").orEmpty(),
            requireArguments().getInt("chapterIndex"), requireArguments().getInt("chapterPos"))
    }
    private var prompt: AlertDialog? = null
    private var searchJob: Job? = null
    private var countJob: Job? = null
    private var countedText: String? = null
    private var draftFile: ChapterDraftFile? = null
    private var incomingBody: String? = null
    private var incomingFile = false
    private var searchGeneration = 0L
    private var searchMatches = emptyList<IntRange>()
    private var searchIndex = -1
    private var searchSpan: BackgroundColorSpan? = null
    private var plainText = false
    private var projection = ContentEditProjection("")
    private var renderedRaw: String? = null
    private var rendering = false
    private var pendingSelection: EditorSelection? = null
    private var pendingScroll: Int? = null
    private var initialSearchAnchor = 0

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        val owner = viewLifecycleOwner
        val ui = binding
        val editor = ui.contentView
        plainText = requireContext().getPrefBoolean(PREF_PLAIN_TEXT, false)
        requireActivity().onBackPressedDispatcher.addCallback(owner) { navigateBack() }
        binding.toolBar.apply {
            val color = requireContext().getToolbarTextColor(false)
            setBackgroundColor(primaryColor)
            setTitleTextColor(color)
            setSubtitleTextColor(ColorUtils.adjustAlpha(color, 0.82f))
            navigationIcon?.mutate()?.setTint(color)
            setNavigationOnClickListener { navigateBack() }
            setOnClickListener { editTitle() }
        }
        initMenu()
        binding.plainTextToggle.isChecked = plainText
        binding.plainTextToggle.setOnCheckedChangeListener { _, checked -> changeMode(checked) }
        // Observe these views, not the window's shared tree, which can outlive a recreated page.
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> ui.updateChrome() }
        editor.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> ui.updatePositionBar() }
        editor.setOnScrollChangeListener { _, _, _, _, _ -> ui.updatePositionBar() }
        binding.positionBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) editor.scrollTo(0, (maxScrollY(editor) * progress.toLong() / bar.max).toInt())
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
        binding.btnUndo.setOnClickListener { historyStep(true) }
        binding.btnRedo.setOnClickListener { historyStep(false) }
        binding.btnFind.setOnClickListener { toggleSearch() }
        val shortcuts = View.OnKeyListener { field, code, event ->
            if (!event.isCtrlPressed) return@OnKeyListener false
            val command: () -> Unit = when (code) {
                KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_Y -> {
                    if (field !== editor) return@OnKeyListener false
                    { historyStep(code == KeyEvent.KEYCODE_Z && !event.isShiftPressed) }
                }
                KeyEvent.KEYCODE_F -> ({ if (!binding.searchBar.isVisible) toggleSearch() else binding.searchInput.requestFocus() })
                KeyEvent.KEYCODE_S -> ::save
                else -> return@OnKeyListener false
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) command()
            true
        }
        editor.setOnKeyListener(shortcuts)
        binding.searchInput.setOnKeyListener(shortcuts)
        binding.replaceInput.setOnKeyListener(shortcuts)
        for (mark in listOf("，", "。", "“", "”", "、", "……", "——")) {
            binding.symbols.addView(AppCompatButton(requireContext(), null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                text = mark
                textSize = 18f
                contentDescription = "${getString(R.string.chapter_edit_symbols)} $mark"
                minWidth = 48.dpToPx(); minimumWidth = minWidth
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    if (!viewModel.ready) return@setOnClickListener
                    editor.requestFocus()
                    val a = editor.selectionStart.coerceAtLeast(0)
                    val b = editor.selectionEnd.coerceAtLeast(0)
                    editor.text?.replace(minOf(a, b), maxOf(a, b), mark)
                    editor.setSelection((minOf(a, b) + mark.length).coerceAtMost(editor.length()))
                }
            }, 48.dpToPx(), 48.dpToPx())
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        val state = savedInstanceState ?: arguments?.getBundle(LEGACY_EDITOR_STATE)
        arguments?.remove(LEGACY_EDITOR_STATE)
        val ui = binding
        val editor = ui.contentView
        renderedRaw = null
        pendingScroll = state?.takeIf { it.containsKey("scroll") }?.getInt("scroll")
        pendingSelection = state?.takeIf { it.containsKey("start") }?.let { EditorSelection(it.getInt("start"), it.getInt("end")) }
        initialSearchAnchor = state?.getInt(STATE_SEARCH_ANCHOR) ?: 0
        setupSearch(state)
        var before = EditorSelection(0)
        var start = 0
        var end = 0
        var inserted = 0
        editor.doBeforeTextChanged { _, _, _, _ -> if (!rendering) before = rawSelection() }
        editor.doOnTextChanged { _, at, removed, count -> start = at; end = at + removed; inserted = count }
        editor.doAfterTextChanged { editable ->
            // A text-only change can reflow lines without changing the EditText bounds.
            if (editor.isLaidOut && !editor.isLayoutRequested) ui.updatePositionBar()
            if (rendering || !viewModel.ready || editable == null) return@doAfterTextChanged
            val (raw, caret) = if (plainText) {
                projection.replaceMatches(listOf(start until end), editable.substring(start, start + inserted))
            } else editable.toString() to (start + inserted)
            if (plainText) projection = ContentEditProjection(raw)
            // Keep the Editable and its composing spans when the IME edits ordinary prose.
            val inSync = !plainText || projection.text.contentEquals(editable)
            if (inSync) renderedRaw = raw
            viewModel.updateDraft(raw, before, EditorSelection(caret))
            if (!inSync) select(EditorSelection(caret))
            scheduleSearch(scrollToMatch = false)
        }
        viewModel.changes.observe(viewLifecycleOwner) { render() }
        val cache = requireContext().cacheDir
        incomingBody = state?.getString("body")
        val id = state?.getString("bodyFile")?.let(UUID::fromString)
        incomingFile = id != null
        draftFile = id?.let { ChapterDraftFile(cache, it) }
        val restoredTitle = state?.getString("draftTitle")
        val baseline = state?.getString("baseline")
        fun open() {
            val body = incomingBody
            val file = draftFile.takeIf { incomingFile }
            viewModel.open(editTarget, restoredTitle, baseline) { body ?: file?.read() }
        }
        binding.errorText.setOnClickListener { if (viewModel.needsLoad) open() }
        open()
    }

    private fun render() {
        if (viewModel.saved) {
            closeEditor()
            return
        }
        val ui = binding
        val vm = viewModel
        val ready = vm.ready
        ui.toolBar.title = if (vm.titleChanged) vm.title else arguments?.getString("title") ?: vm.title
        ui.toolBar.setSubtitle(when (vm.operation) {
            ChapterEditViewModel.Operation.LOAD -> R.string.chapter_edit_loading
            ChapterEditViewModel.Operation.RESTORE -> R.string.chapter_edit_restoring
            ChapterEditViewModel.Operation.SAVE -> R.string.chapter_edit_saving
            null -> if (vm.hasChanges) R.string.chapter_edit_dirty else R.string.chapter_edit_clean
        })
        ui.plainTextToggle.isEnabled = vm.hasDraft
        ui.toolBar.menu.findItem(R.id.menu_content_plain_text).isEnabled = vm.hasDraft
        ui.toolBar.menu.findItem(R.id.menu_copy_all).isEnabled = vm.hasDraft
        ui.contentView.isEnabled = ready
        ui.toolBar.menu.findItem(R.id.menu_save).isEnabled = ready
        ui.toolBar.menu.findItem(R.id.menu_chapter_rename).isEnabled = ready
        ui.toolBar.menu.findItem(R.id.menu_reset).isEnabled = ready
        ui.toolBar.menu.findItem(R.id.menu_chapter_discard).isEnabled = ready && vm.hasChanges
        ui.btnUndo.isEnabled = ready && vm.history.canUndo
        ui.btnRedo.isEnabled = ready && vm.history.canRedo
        ui.btnReplace.isEnabled = ready && searchMatches.isNotEmpty()
        ui.btnReplaceAll.isEnabled = ui.btnReplace.isEnabled
        ui.errorText.text = vm.error
        ui.errorText.isVisible = vm.error != null
        if (vm.operation != null) ui.rlLoading.visible() else ui.rlLoading.gone()
        val raw = vm.draftText ?: return
        if (ready) {
            incomingBody = null
            incomingFile = false
        }
        if (raw === renderedRaw) {
            countCharacters(if (plainText) projection.text else raw)
            return
        }
        val first = renderedRaw == null
        val selection = if (first) pendingSelection ?: EditorSelection(resolveEditorPosition(raw, editTarget.chapterPos,
            arguments?.getString("anchor"))) else rawSelection()
        setBody(raw, selection)
        scheduleSearch(false, if (first) initialSearchAnchor else ui.contentView.selectionStart)
        if (first) {
            val editor = ui.contentView
            val savedScroll = pendingScroll
            editor.doOnLayout {
                val layout = editor.layout ?: return@doOnLayout
                val top = layout.getLineTop(layout.getLineForOffset(editor.selectionStart.coerceAtLeast(0)))
                editor.scrollTo(0, (savedScroll ?: top).coerceIn(0, maxScrollY(editor)))
            }
            pendingScroll = null
            pendingSelection = null
        }
    }

    private fun rawSelection(): EditorSelection {
        val editor = binding.contentView
        val a = editor.selectionStart.coerceAtLeast(0)
        val b = editor.selectionEnd.coerceAtLeast(0)
        return if (plainText) EditorSelection(projection.rawOffset(a, a >= b), projection.rawOffset(b, b >= a))
        else EditorSelection(a, b)
    }

    private fun select(selection: EditorSelection) {
        val editor = binding.contentView
        fun offset(raw: Int) = (if (plainText) projection.displayOffset(raw) else raw).coerceIn(0, editor.length())
        editor.setSelection(offset(selection.start), offset(selection.end))
    }

    private fun setBody(raw: String, selection: EditorSelection) {
        renderedRaw = raw
        if (plainText && projection.raw !== raw) projection = ContentEditProjection(raw)
        val displayed = if (plainText) projection.text else raw
        countCharacters(displayed)
        val editor = binding.contentView
        rendering = true
        try {
            if (!displayed.contentEquals(editor.text)) editor.setText(displayed)
            select(selection)
        } finally { rendering = false }
    }

    private fun historyStep(backwards: Boolean) {
        viewModel.step(backwards)?.let(::select)
    }

    private fun initMenu() = with(binding.toolBar) {
        inflateMenu(R.menu.content_edit)
        menu.findItem(R.id.menu_content_plain_text).isChecked = plainText
        menu.applyTint(requireContext())
        setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_search -> toggleSearch()
                R.id.menu_save -> save()
                R.id.menu_chapter_rename -> editTitle()
                R.id.menu_chapter_discard -> requestExit()
                R.id.menu_reset -> showPrompt(AlertDialog.Builder(requireContext())
                    .setTitle(R.string.chapter_edit_restore).setMessage(R.string.chapter_edit_restore_info)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.chapter_edit_restore) { _, _ -> viewModel.restoreOriginal(rawSelection()) })
                R.id.menu_copy_all -> requireContext().sendToClip("${binding.toolBar.title}\n${binding.contentView.text}")
                R.id.menu_content_plain_text -> changeMode(!plainText)
            }
            true
        }
    }

    private fun changeMode(enabled: Boolean) {
        if (plainText == enabled) return
        val editor = binding.contentView
        val selection = rawSelection()
        val top = editor.layout?.let { it.getLineStart(it.getLineForVertical(editor.scrollY)) } ?: 0
        val rawTop = if (plainText) projection.rawOffset(top) else top
        plainText = enabled
        binding.plainTextToggle.isChecked = enabled
        binding.toolBar.menu.findItem(R.id.menu_content_plain_text).isChecked = enabled
        requireContext().putPrefBoolean(PREF_PLAIN_TEXT, enabled)
        viewModel.draftText?.let { setBody(it, selection) }
        editor.doOnLayout {
            val offset = if (plainText) projection.displayOffset(rawTop) else rawTop
            editor.layout?.let { layout ->
                editor.scrollTo(0, layout.getLineTop(layout.getLineForOffset(offset.coerceIn(0, editor.length()))))
            }
        }
        scheduleSearch(false)
    }

    private fun countCharacters(text: String) {
        if (countedText === text) return
        countedText = text
        countJob?.cancel()
        countJob = viewLifecycleOwner.lifecycleScope.launch {
            val count = if (text.length < 8192) text.codePointCount(0, text.length) else {
                delay(120)
                withContext(Default) { text.codePointCount(0, text.length) }
            }
            binding.characterCount.text = getString(R.string.chapter_edit_characters, count)
        }
    }

    private fun FragmentContentEditBinding.updateChrome() {
        // On a landscape phone the IME can leave less than 240dp for the entire editor.
        val height = root.height
        val search = searchBar.isVisible
        documentInfo.isVisible = !search && height >= 300.dpToPx()
        editorTools.isVisible = height >= (if (search) 440 else 200).dpToPx()
        toolBar.isVisible = !search || height >= 240.dpToPx()
    }

    private fun showPrompt(builder: AlertDialog.Builder): AlertDialog? {
        if (prompt != null) return null
        return builder.create().also { alert ->
            prompt = alert
            alert.setOnDismissListener { if (prompt === alert) prompt = null }
            alert.show()
        }
    }

    private fun editTitle() {
        if (!viewModel.ready || prompt != null) return
        val input = DialogEditTextBinding.inflate(layoutInflater)
        input.editView.apply { setSingleLine(); setText(viewModel.title); selectAll() }
        val alert = showPrompt(AlertDialog.Builder(requireContext()).setTitle(R.string.chapter_edit_rename)
            .setView(input.root).setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.sure, null)) ?: return
        alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val title = input.editView.text.toString()
            if (title.isBlank()) input.editView.error = getString(R.string.chapter_edit_empty_title)
            else { viewModel.rename(title); alert.dismiss() }
        }
    }

    private fun navigateBack() {
        if (binding.searchBar.isVisible) toggleSearch() else requestExit()
    }

    private fun requestExit() {
        if (viewModel.operation == ChapterEditViewModel.Operation.SAVE) return
        if (!viewModel.hasChanges) { closeEditor(); return }
        showPrompt(AlertDialog.Builder(requireContext()).setTitle(R.string.chapter_edit_leave)
            .setNeutralButton(R.string.chapter_edit_stay, null)
            .setNegativeButton(R.string.chapter_edit_discard) { _, _ -> closeEditor() }
            .apply { if (viewModel.ready) setPositiveButton(R.string.action_save) { _, _ -> save() } })
    }

    private fun save() {
        if (!viewModel.ready) return
        if (!viewModel.hasChanges) closeEditor() else viewModel.save(editTarget)
    }

    private fun closeEditor() {
        draftFile?.discard()
        requireActivity().finish()
    }

    private fun replaceMatches(all: Boolean) {
        val raw = viewModel.draftText ?: return
        val range = searchMatches.getOrNull(searchIndex) ?: return
        if (!viewModel.ready) return
        val ranges = if (all) searchMatches else listOf(range)
        val generation = searchGeneration
        val replacement = binding.replaceInput.text.toString()
        fun apply() {
            if (!viewModel.ready || generation != searchGeneration) return
            val (next, caret) = if (plainText) projection.replaceMatches(ranges, replacement)
                else replaceRawMatches(raw, ranges, replacement)
            if (next == raw) { moveToMatch(1); return }
            val selection = EditorSelection(caret)
            viewModel.updateDraft(next, rawSelection(), selection)
            select(selection)
            scheduleSearch(!all, binding.contentView.selectionEnd + if (range.isEmpty()) 1 else 0)
        }
        if (!all) apply() else showPrompt(AlertDialog.Builder(requireContext()).setTitle(R.string.chapter_edit_all)
            .setMessage(getString(R.string.chapter_edit_confirm_all, ranges.size)).setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.chapter_edit_all) { _, _ -> apply() })
    }

    private fun setupSearch(savedState: Bundle?) {
        binding.replaceInput.setText(savedState?.getString(STATE_REPLACEMENT).orEmpty())
        binding.searchInput.setText(savedState?.getString(STATE_SEARCH_QUERY).orEmpty())
        binding.searchRegex.isChecked = savedState?.getBoolean(STATE_SEARCH_REGEX) == true
        binding.searchMatchCase.isChecked = savedState?.getBoolean(STATE_SEARCH_CASE) == true
        binding.searchBar.isVisible = savedState?.getBoolean(STATE_SEARCH_VISIBLE) == true
        binding.searchInput.doAfterTextChanged { scheduleSearch(scrollToMatch = true) }
        binding.searchRegex.setOnCheckedChangeListener { _, _ -> scheduleSearch(scrollToMatch = true) }
        binding.searchMatchCase.setOnCheckedChangeListener { _, _ -> scheduleSearch(scrollToMatch = true) }
        binding.btnSearchPrev.setOnClickListener { moveToMatch(-1) }
        binding.btnSearchNext.setOnClickListener { moveToMatch(1) }
        fun showOptions(visible: Boolean) {
            binding.searchOptions.isVisible = visible
            binding.btnOptions.isSelected = visible
            binding.btnOptions.setContentDescription(getString(if (visible) R.string.chapter_edit_hide_options else R.string.chapter_edit_options))
        }
        showOptions(savedState?.getBoolean("searchOptions") == true)
        binding.btnOptions.setOnClickListener { showOptions(!binding.searchOptions.isVisible) }
        binding.btnReplace.setOnClickListener { replaceMatches(false) }
        binding.btnReplaceAll.setOnClickListener { replaceMatches(true) }
        binding.btnCloseSearch.setOnClickListener { toggleSearch() }
        binding.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                moveToMatch(1)
                true
            } else false
        }
        scheduleSearch(scrollToMatch = false, anchor = savedState?.getInt(STATE_SEARCH_ANCHOR) ?: 0)
    }

    private fun toggleSearch() {
        binding.searchBar.isVisible = !binding.searchBar.isVisible
        binding.updateChrome()
        if (binding.searchBar.isVisible) {
            binding.searchInput.requestFocus()
            binding.searchInput.showSoftInput()
        } else {
            binding.searchInput.hideSoftInput()
            binding.contentView.requestFocus()
        }
        scheduleSearch(scrollToMatch = true)
    }

    private fun scheduleSearch(
        scrollToMatch: Boolean,
        anchor: Int = binding.contentView.selectionStart.coerceAtLeast(0),
    ) {
        searchJob?.cancel()
        val generation = ++searchGeneration
        clearSearchHighlight()
        searchMatches = emptyList()
        searchIndex = -1
        binding.btnSearchPrev.isEnabled = false
        binding.btnSearchNext.isEnabled = false
        binding.btnReplace.isEnabled = false
        binding.btnReplaceAll.isEnabled = false
        binding.searchInput.error = null
        binding.searchCount.text = "0/0"
        val query = binding.searchInput.text?.toString().orEmpty()
        if (!binding.searchBar.isVisible || query.isEmpty()) return
        val text = binding.contentView.text?.toString().orEmpty()
        val regex = binding.searchRegex.isChecked
        val matchCase = binding.searchMatchCase.isChecked
        val owner = viewLifecycleOwner
        binding.searchCount.text = getString(R.string.loading)
        searchJob = owner.lifecycleScope.launch {
            delay(120)
            val matches = try {
                withContext(Default) { findContentMatches(text, query, regex, matchCase) { ensureActive() } }
            } catch (error: PatternSyntaxException) {
                if (generation == searchGeneration) {
                    binding.searchInput.error = getString(R.string.content_search_invalid_regex)
                    binding.searchCount.text = "0/0"
                }
                return@launch
            }
            if (generation != searchGeneration) return@launch
            searchMatches = matches
            searchIndex = matches.indexOfFirst { it.first >= anchor }.let {
                if (it >= 0) it else if (matches.isEmpty()) -1 else 0
            }
            showCurrentMatch(scrollToMatch)
        }
    }

    private fun moveToMatch(direction: Int) {
        if (searchMatches.isEmpty()) return
        searchIndex = cycleContentMatchIndex(searchIndex, direction, searchMatches.size)
        showCurrentMatch(scrollToMatch = true)
    }

    private fun showCurrentMatch(scrollToMatch: Boolean) {
        clearSearchHighlight()
        val range = searchMatches.getOrNull(searchIndex)
        binding.btnSearchPrev.isEnabled = range != null
        binding.btnSearchNext.isEnabled = range != null
        binding.btnReplace.isEnabled = range != null && viewModel.ready
        binding.btnReplaceAll.isEnabled = binding.btnReplace.isEnabled
        binding.searchCount.text = "${searchIndex + 1}/${searchMatches.size}"
        if (range == null) return
        val contentView = binding.contentView
        val editable = contentView.text ?: return
        if (!range.isEmpty()) {
            searchSpan = object : BackgroundColorSpan(ColorUtils.adjustAlpha(primaryColor, 0.35f)), NoCopySpan {}.also {
                editable.setSpan(it, range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (!scrollToMatch) return
        contentView.setSelection(range.first, range.last + 1)
        val generation = searchGeneration
        contentView.post {
            if (!contentView.isAttachedToWindow || generation != searchGeneration ||
                searchMatches.getOrNull(searchIndex) != range
            ) return@post
            val layout = contentView.layout ?: return@post
            val lineTop = layout.getLineTop(layout.getLineForOffset(range.first))
            contentView.scrollTo(0, (lineTop - contentView.height / 3).coerceIn(0, maxScrollY(contentView)))
        }
    }

    private fun clearSearchHighlight() {
        searchSpan?.let { binding.contentView.text?.removeSpan(it) }
        searchSpan = null
    }

    private fun maxScrollY(content: TextView): Int =
        ((content.layout?.height ?: 0) + content.totalPaddingTop + content.totalPaddingBottom - content.height).coerceAtLeast(0)

    private fun FragmentContentEditBinding.updatePositionBar() {
        val max = maxScrollY(contentView)
        positionBarContainer.visibility = if (max > 0) View.VISIBLE else View.INVISIBLE
        positionBar.isEnabled = max > 0
        positionBar.progress = if (max == 0) 0 else (contentView.scrollY.coerceIn(0, max) * 10000L / max).toInt()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (viewModel.hasChanges) outState.putString("baseline", viewModel.baselineId)
        val raw = if (viewModel.bodyChanged) viewModel.draftText else incomingBody
        when {
            raw == null && incomingFile -> outState.putString("bodyFile", draftFile?.id?.toString())
            raw == null -> Unit
            raw.length <= ChapterDraftFile.INLINE_LIMIT -> outState.putString("body", raw)
            else -> {
                val file = draftFile ?: ChapterDraftFile(requireContext().cacheDir).also { draftFile = it }
                outState.putString("bodyFile", file.id.toString())
                try { file.write(raw) } catch (e: IOException) {
                    toastOnUi(getString(R.string.chapter_edit_draft_error, e.localizedMessage))
                }
            }
        }
        if (viewModel.titleChanged) outState.putString("draftTitle", viewModel.title)
        if (view == null) return
        val caret = pendingSelection ?: rawSelection()
        outState.putInt("start", caret.start); outState.putInt("end", caret.end)
        outState.putInt("scroll", pendingScroll ?: binding.contentView.scrollY)
        outState.putString(STATE_REPLACEMENT, binding.replaceInput.text?.toString())
        outState.putString(STATE_SEARCH_QUERY, binding.searchInput.text?.toString())
        outState.putBoolean(STATE_SEARCH_VISIBLE, binding.searchBar.isVisible)
        outState.putBoolean(STATE_SEARCH_REGEX, binding.searchRegex.isChecked)
        outState.putBoolean(STATE_SEARCH_CASE, binding.searchMatchCase.isChecked)
        outState.putBoolean("searchOptions", binding.searchOptions.isVisible)
        outState.putInt(STATE_SEARCH_ANCHOR, searchMatches.getOrNull(searchIndex)?.first ?: initialSearchAnchor)
    }

    override fun onDestroyView() {
        countJob?.cancel()
        countedText = null
        searchJob?.cancel()
        searchGeneration++
        clearSearchHighlight()
        prompt?.dismiss()
        prompt = null
        super.onDestroyView()
    }
}
