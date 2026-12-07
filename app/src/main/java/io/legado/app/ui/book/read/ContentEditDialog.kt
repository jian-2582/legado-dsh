package io.legado.app.ui.book.read

import android.content.Intent
import android.os.Bundle
import androidx.fragment.app.Fragment

/** Restored by class name if an older APK left its editor open. Never launches a dialog. */
@Deprecated("Only for restoring reader tasks created before the full-page editor")
class ContentEditDialog : Fragment() {
    private var draftState: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep editor state, not the old dialog/window hierarchy, when crossing the activity boundary.
        draftState = savedInstanceState?.let(::Bundle)?.apply {
            val keys = setOf("baseline", "body", "bodyFile", "draftTitle", "start", "end", "scroll", "replacement",
                "contentSearchQuery", "contentSearchVisible", "contentSearchRegex", "contentSearchCase",
                "searchOptions", "contentSearchAnchor")
            keySet().filterNot(keys::contains).forEach(::remove)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        draftState?.let(outState::putAll)
    }

    override fun onResume() {
        super.onResume()
        arguments?.let { target ->
            startActivity(Intent(requireContext(), ContentEditActivity::class.java)
                .putExtras(target).putExtra(LEGACY_EDITOR_STATE, draftState))
        }
        parentFragmentManager.beginTransaction().remove(this).commit()
    }
}

internal const val LEGACY_EDITOR_STATE = "legacyContentEditState"
