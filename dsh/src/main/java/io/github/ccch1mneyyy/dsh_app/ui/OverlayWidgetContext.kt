package io.github.ccch1mneyyy.dsh_app.ui

import android.content.Context
import androidx.appcompat.view.ContextThemeWrapper
import io.github.ccch1mneyyy.dsh_app.R

/** Overlay windows also run from services without an AppCompat activity theme. */
internal fun overlayWidgetContext(context: Context): Context =
    ContextThemeWrapper(context, R.style.DshOverlayWidgets)
