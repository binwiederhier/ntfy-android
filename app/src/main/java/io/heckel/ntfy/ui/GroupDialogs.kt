package io.heckel.ntfy.ui

import android.app.AlertDialog
import android.content.Context
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.heckel.ntfy.R

/**
 * Shared dialogs for creating and renaming subscription groups.
 */
object GroupDialogs {
    fun showNameDialog(
        context: Context,
        titleRes: Int,
        initialName: String?,
        existingNames: Collection<String>,
        onConfirm: (String) -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_group_name, null)
        val nameLayout = view.findViewById<TextInputLayout>(R.id.group_dialog_name_layout)
        val nameEditText = view.findViewById<TextInputEditText>(R.id.group_dialog_name)
        nameEditText.setText(initialName.orEmpty())
        nameEditText.setSelection(nameEditText.text?.length ?: 0)

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(titleRes)
            .setView(view)
            .setPositiveButton(R.string.group_dialog_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = nameEditText.text?.toString()?.trim().orEmpty()
                val error = when {
                    name.isEmpty() -> context.getString(R.string.group_dialog_error_empty)
                    existingNames.any { it.equals(name, ignoreCase = true) } ->
                        context.getString(R.string.group_dialog_error_duplicate)
                    else -> null
                }
                if (error != null) {
                    nameLayout.error = error
                } else {
                    nameLayout.error = null
                    onConfirm(name)
                    dialog.dismiss()
                }
            }
            nameEditText.requestFocus()
        }
        dialog.show()
    }
}
