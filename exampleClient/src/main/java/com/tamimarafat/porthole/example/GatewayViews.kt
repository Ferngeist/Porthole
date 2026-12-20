package com.tamimarafat.porthole.example

import android.content.Context
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** The example screen: workspace key, network switch, action buttons and status output. */
internal class GatewayViews(
    private val context: Context,
) {
    private val buttons = mutableListOf<Button>()
    val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val key =
        EditText(context)
            .apply {
                setHint(R.string.workspace_key)
                setText(R.string.default_workspace_key)
            }.also(content::addView)
    val network =
        CheckBox(context)
            .apply {
                setText(R.string.network)
                isChecked = true
            }.also(content::addView)
    val status = TextView(context).apply { setTextIsSelectable(true) }.also(content::addView)

    fun addButton(
        label: Int,
        click: () -> Unit,
    ) {
        val button =
            Button(context).apply {
                isAllCaps = false
                setText(label)
                setOnClickListener { click() }
            }
        buttons.add(button)
        content.addView(button, content.childCount - 1)
    }

    fun setEnabled(enabled: Boolean) {
        buttons.forEach { it.isEnabled = enabled }
        key.isEnabled = enabled
        network.isEnabled = enabled
    }

    fun scroll(): ScrollView {
        val margin = (24 * context.resources.displayMetrics.density).roundToInt()
        return ScrollView(context).apply {
            addView(content)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left + margin, bars.top + margin, bars.right + margin, bars.bottom + margin)
                insets
            }
        }
    }
}
