package io.heckel.ntfy.ui

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import io.heckel.ntfy.R
import io.heckel.ntfy.account.AccountApi
import io.heckel.ntfy.account.AccountManager
import io.heckel.ntfy.account.FirstSyncMode
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.util.AfterChangedTextWatcher
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.formatBytes
import io.heckel.ntfy.util.validUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.NumberFormat

/**
 * The "ntfy account" screen: log in or sign up when logged out; the account, its usage, and
 * "Sync now", "Change password" and "Log out" when logged in. All of it is optional: without
 * an account, the app works as it always did.
 */
class AccountFragment : DialogFragment() {
    private lateinit var accountManager: AccountManager
    private lateinit var listener: AccountDialogListener

    private lateinit var loginView: View
    private lateinit var loggedInView: View
    private lateinit var toolbar: MaterialToolbar
    private lateinit var expiredView: TextView
    private lateinit var descriptionView: TextView
    private lateinit var serverUrlView: TextInputEditText
    private lateinit var usernameLayout: TextInputLayout
    private lateinit var usernameView: TextInputEditText
    private lateinit var passwordView: TextInputEditText
    private lateinit var passwordConfirmLayout: TextInputLayout
    private lateinit var passwordConfirmView: TextInputEditText
    private lateinit var termsView: CheckBox
    private lateinit var loginButton: Button
    private lateinit var signupToggle: Button
    private lateinit var loginProgress: ProgressBar
    private lateinit var loginErrorView: TextView
    private lateinit var loggedInUserView: TextView
    private lateinit var loggedInServerView: TextView
    private lateinit var detailsView: View
    private lateinit var tierView: TextView
    private lateinit var usageView: LinearLayout
    private lateinit var reservationsLabelView: TextView
    private lateinit var reservationsView: TextView
    private lateinit var syncButton: Button

    private var signupMode = false
    private var loginRunning = false // The form stays locked, whatever else updates it meanwhile
    private var serverConfig: AccountApi.ServerConfig? = null // Of the server in the form, if it told us
    private var serverConfigJob: Job? = null

    interface AccountDialogListener {
        fun onAccountChanged()
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = activity as AccountDialogListener
        accountManager = AccountManager.getInstance(context)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        if (activity == null) {
            throw IllegalStateException("Activity cannot be null")
        }

        // Build root view
        val view = requireActivity().layoutInflater.inflate(R.layout.fragment_account_dialog, null)
        toolbar = view.findViewById(R.id.account_dialog_toolbar)
        toolbar.setNavigationOnClickListener {
            dismiss()
        }
        loginView = view.findViewById(R.id.account_dialog_login_view)
        expiredView = view.findViewById(R.id.account_dialog_expired)
        descriptionView = view.findViewById(R.id.account_dialog_description)
        loggedInView = view.findViewById(R.id.account_dialog_logged_in_view)
        serverUrlView = view.findViewById(R.id.account_dialog_server_url)
        usernameLayout = view.findViewById(R.id.account_dialog_username_layout)
        usernameView = view.findViewById(R.id.account_dialog_username)
        passwordView = view.findViewById(R.id.account_dialog_password)
        passwordConfirmLayout = view.findViewById(R.id.account_dialog_password_confirm_layout)
        passwordConfirmView = view.findViewById(R.id.account_dialog_password_confirm)
        termsView = view.findViewById(R.id.account_dialog_terms)
        loginButton = view.findViewById(R.id.account_dialog_login_button)
        signupToggle = view.findViewById(R.id.account_dialog_signup_toggle)
        loginProgress = view.findViewById(R.id.account_dialog_login_progress)
        loginErrorView = view.findViewById(R.id.account_dialog_login_error)
        loggedInUserView = view.findViewById(R.id.account_dialog_logged_in_user)
        loggedInServerView = view.findViewById(R.id.account_dialog_logged_in_server)
        detailsView = view.findViewById(R.id.account_dialog_details)
        tierView = view.findViewById(R.id.account_dialog_tier)
        usageView = view.findViewById(R.id.account_dialog_usage)
        reservationsLabelView = view.findViewById(R.id.account_dialog_reservations_label)
        reservationsView = view.findViewById(R.id.account_dialog_reservations)
        syncButton = view.findViewById(R.id.account_dialog_sync_button)

        // Login and sign-up form, defaulting to the default server
        val repository = Repository.getInstance(requireContext())
        serverUrlView.setText(accountManager.baseUrl() ?: repository.getDefaultBaseUrl() ?: getString(R.string.app_base_url))
        usernameView.setText(accountManager.username() ?: "") // Set after an expired login
        val textWatcher = AfterChangedTextWatcher {
            validateInput()
        }
        serverUrlView.addTextChangedListener(AfterChangedTextWatcher {
            validateInput()
            loadServerConfig(delayMillis = SERVER_CONFIG_DELAY_MILLIS)
        })
        usernameView.addTextChangedListener(textWatcher)
        passwordView.addTextChangedListener(textWatcher)
        passwordConfirmView.addTextChangedListener(textWatcher)
        termsView.setOnCheckedChangeListener { _, _ ->
            validateInput()
        }
        loginButton.setOnClickListener {
            loginOrSignup()
        }
        signupToggle.setOnClickListener {
            signupMode = !signupMode
            updateLoginForm()
        }

        // Account details
        syncButton.setOnClickListener {
            syncButton.isEnabled = false
            sync(firstSyncMode = null, afterLogin = false, quiet = false)
        }
        view.findViewById<Button>(R.id.account_dialog_password_button).setOnClickListener {
            showChangePassword()
        }
        view.findViewById<Button>(R.id.account_dialog_web_button).setOnClickListener {
            openWebApp()
        }
        view.findViewById<Button>(R.id.account_dialog_logout_button).setOnClickListener {
            confirmLogout()
        }

        // Build dialog
        val dialog = Dialog(requireContext(), R.style.Theme_App_FullScreenDialog)
        dialog.setContentView(view)
        updateView()
        if (accountManager.loggedIn()) {
            sync(firstSyncMode = null, afterLogin = false, quiet = true) // Usage and plan may be out of date
        } else {
            loadServerConfig(delayMillis = 0)
        }
        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (!accountManager.loggedIn()) {
            // Show keyboard after the dialog is fully visible
            val focusView = if (usernameView.text.isNullOrEmpty()) usernameView else passwordView
            focusView.postDelayed({
                if (!isAdded) return@postDelayed // Closed meanwhile
                focusView.requestFocus()
                val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(focusView, InputMethodManager.SHOW_IMPLICIT)
            }, 200)
        }
    }

    private fun updateView() {
        if (accountManager.loggedIn()) {
            loginView.visibility = View.GONE
            loggedInView.visibility = View.VISIBLE
            loggedInUserView.text = accountManager.username()
            loggedInServerView.text = accountManager.baseUrl()
            updateAccountDetails()
        } else {
            loginView.visibility = View.VISIBLE
            loggedInView.visibility = View.GONE
            expiredView.visibility = if (accountManager.expired()) View.VISIBLE else View.GONE
            updateLoginForm()
        }
    }

    /**
     * Shows the form as login or sign-up. Sign-up is only offered if the server says it allows it.
     */
    private fun updateLoginForm() {
        val config = serverConfig
        val canSignup = config?.enableSignup == true
        if (!canSignup) {
            signupMode = false
        }
        val termsUrl = config?.termsUrl?.takeIf { it.isNotEmpty() }
        signupToggle.visibility = if (canSignup) View.VISIBLE else View.GONE
        signupToggle.setText(if (signupMode) R.string.account_dialog_signup_toggle_login else R.string.account_dialog_signup_toggle_signup)
        descriptionView.setText(if (signupMode) R.string.account_dialog_signup_description else R.string.account_dialog_login_description)
        usernameLayout.hint = getString(if (signupMode) R.string.account_dialog_username_hint else R.string.account_dialog_username_or_email_hint)
        passwordConfirmLayout.visibility = if (signupMode) View.VISIBLE else View.GONE
        termsView.visibility = if (signupMode && termsUrl != null) View.VISIBLE else View.GONE
        termsView.text = getString(R.string.account_dialog_signup_terms, termsUrl ?: "")
        loginButton.setText(if (signupMode) R.string.account_dialog_signup_button else R.string.account_dialog_login_button)
        loginErrorView.visibility = View.GONE
        validateInput()
    }

    /**
     * Asks the server in the form what it offers, a moment after the user stopped typing its address.
     */
    private fun loadServerConfig(delayMillis: Long) {
        serverConfigJob?.cancel()
        serverConfig = null
        val serverUrl = serverUrl()
        if (!validUrl(serverUrl)) {
            updateLoginForm()
            return
        }
        serverConfigJob = lifecycleScope.launch {
            delay(delayMillis)
            val config = try {
                withContext(Dispatchers.IO) {
                    accountManager.serverConfig(serverUrl)
                }
            } catch (e: Exception) {
                Log.d(TAG, "Unable to load config of $serverUrl: ${e.message}")
                null
            }
            if (!isAdded || serverUrl != serverUrl()) return@launch
            serverConfig = config
            updateLoginForm()
        }
    }

    private fun validateInput() {
        val username = usernameView.text?.toString() ?: ""
        val password = passwordView.text?.toString() ?: ""
        val signupValid = !signupMode || (
            password == (passwordConfirmView.text?.toString() ?: "") &&
            (termsView.visibility != View.VISIBLE || termsView.isChecked)
        )
        loginButton.isEnabled = !loginRunning && validUrl(serverUrl()) && username.isNotEmpty() && password.isNotEmpty() && signupValid
    }

    private fun serverUrl(): String {
        return (serverUrlView.text?.toString() ?: "").trim().trimEnd('/')
    }

    private fun loginOrSignup() {
        val serverUrl = serverUrl()
        val username = usernameView.text?.toString() ?: ""
        val password = passwordView.text?.toString() ?: ""
        val signup = signupMode
        val acceptTerms = termsView.isChecked
        enableLoginForm(false)
        loginProgress.visibility = View.VISIBLE
        loginErrorView.visibility = View.GONE
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (signup) {
                        accountManager.signup(serverUrl, username, password, acceptTerms)
                    } else {
                        accountManager.login(serverUrl, username, password)
                    }
                }
                listener.onAccountChanged()
                sync(firstSyncMode = null, afterLogin = true, quiet = false)
            } catch (e: Exception) {
                Log.w(TAG, "Login failed", e)
                if (!isAdded) return@launch
                loginProgress.visibility = View.GONE
                loginErrorView.text = loginError(e, signup)
                loginErrorView.visibility = View.VISIBLE
                enableLoginForm(true)
                if (accountManager.loggedIn()) {
                    updateView() // Signed up, but the login right after failed half way
                }
            }
        }
    }

    private fun loginError(e: Exception, signup: Boolean): String {
        val apiError = e as? AccountApi.ApiException
        return when {
            e is AccountApi.UnauthorizedException -> getString(R.string.account_dialog_login_error_unauthorized)
            signup && apiError?.code == ERROR_CODE_USER_EXISTS -> getString(R.string.account_dialog_signup_error_username_taken)
            signup && apiError?.status == 429 -> getString(R.string.account_dialog_signup_error_limit_reached)
            signup -> getString(R.string.account_dialog_signup_error, e.message)
            else -> getString(R.string.account_dialog_login_error, e.message)
        }
    }

    /**
     * Syncs, and asks how to reconcile the phone and the account if this is the first sync and they
     * have different topics. Backing out of that question right after logging in logs out again.
     */
    private fun sync(firstSyncMode: FirstSyncMode?, afterLogin: Boolean, quiet: Boolean) {
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    accountManager.sync(firstSyncMode)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Sync failed", e)
                if (!isAdded) return@launch
                if (!quiet) {
                    Toast.makeText(requireContext(), getString(R.string.account_dialog_sync_error, e.message), Toast.LENGTH_LONG).show()
                }
                if (afterLogin) dismiss() else syncButton.isEnabled = true // Retried in the background
                return@launch
            }
            if (!isAdded) return@launch // Dialog closed meanwhile
            when (result) {
                is AccountManager.SyncResult.NeedsFirstSyncChoice -> askFirstSyncMode(result, afterLogin)
                is AccountManager.SyncResult.Done -> {
                    if (!quiet) {
                        Toast.makeText(requireContext(), R.string.account_dialog_sync_done, Toast.LENGTH_SHORT).show()
                    }
                    if (afterLogin) {
                        dismiss()
                    } else {
                        syncButton.isEnabled = true
                        updateView()
                    }
                }
                else -> { // Expired or logged out meanwhile
                    listener.onAccountChanged()
                    loginProgress.visibility = View.GONE
                    enableLoginForm(true)
                    updateView()
                }
            }
        }
    }

    private fun askFirstSyncMode(choice: AccountManager.SyncResult.NeedsFirstSyncChoice, afterLogin: Boolean) {
        val modes = arrayOf(FirstSyncMode.MERGE, FirstSyncMode.USE_ACCOUNT, FirstSyncMode.USE_PHONE)
        val labels = arrayOf(
            getString(R.string.account_dialog_first_sync_merge),
            getString(R.string.account_dialog_first_sync_use_account, choice.phoneOnly),
            getString(R.string.account_dialog_first_sync_use_phone, choice.accountOnly)
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.account_dialog_first_sync_title)
            .setItems(labels) { _, which ->
                sync(modes[which], afterLogin, quiet = false)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                cancelFirstSync(afterLogin)
            }
            .setOnCancelListener {
                cancelFirstSync(afterLogin)
            }
            .show()
    }

    private fun cancelFirstSync(afterLogin: Boolean) {
        if (!afterLogin) {
            syncButton.isEnabled = true
            return
        }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                accountManager.logout()
            }
            listener.onAccountChanged()
            loginProgress.visibility = View.GONE
            enableLoginForm(true)
            updateView()
        }
    }

    private fun enableLoginForm(enable: Boolean) {
        loginRunning = !enable
        serverUrlView.isEnabled = enable
        usernameView.isEnabled = enable
        passwordView.isEnabled = enable
        passwordConfirmView.isEnabled = enable
        termsView.isEnabled = enable
        signupToggle.isEnabled = enable
        validateInput()
    }

    /**
     * Shows the plan, usage and reserved topics as of the last sync.
     */
    private fun updateAccountDetails() {
        val account = accountManager.account()
        val limits = account?.limits
        val stats = account?.stats
        if (account == null || limits == null || stats == null) {
            detailsView.visibility = View.GONE
            return
        }
        detailsView.visibility = View.VISIBLE
        tierView.text = account.tier?.name?.takeIf { it.isNotEmpty() }
            ?: getString(if (account.role == ROLE_ADMIN) R.string.account_dialog_tier_admin else R.string.account_dialog_tier_basic)

        // Usage: only what this account can use at all
        val numbers = NumberFormat.getIntegerInstance()
        usageView.removeAllViews()
        addUsage(R.string.account_dialog_usage_messages, stats.messages, limits.messages, numbers::format)
        addUsage(R.string.account_dialog_usage_emails, stats.emails, limits.emails, numbers::format)
        addUsage(R.string.account_dialog_usage_calls, stats.calls, limits.calls, numbers::format)
        addUsage(R.string.account_dialog_usage_reservations, stats.reservations, limits.reservations, numbers::format)
        addUsage(R.string.account_dialog_usage_attachments, stats.attachmentTotalSize, limits.attachmentTotalSize) { formatBytes(it) }

        // Reserved topics
        val reservations = account.reservations ?: emptyList()
        val showReservations = reservations.isNotEmpty()
        reservationsLabelView.visibility = if (showReservations) View.VISIBLE else View.GONE
        reservationsView.visibility = if (showReservations) View.VISIBLE else View.GONE
        reservationsView.text = reservations.joinToString("\n") { reservation ->
            val format = when (reservation.everyone) {
                EVERYONE_READ_WRITE -> R.string.account_dialog_reservations_read_write
                EVERYONE_READ_ONLY -> R.string.account_dialog_reservations_read_only
                EVERYONE_WRITE_ONLY -> R.string.account_dialog_reservations_write_only
                else -> R.string.account_dialog_reservations_deny_all
            }
            getString(format, reservation.topic)
        }
    }

    private fun addUsage(title: Int, used: Long, limit: Long, format: (Long) -> String) {
        if (limit <= 0) {
            return
        }
        val row = layoutInflater.inflate(R.layout.item_account_usage, usageView, false)
        row.findViewById<TextView>(R.id.account_usage_title).setText(title)
        row.findViewById<TextView>(R.id.account_usage_value).text = getString(R.string.account_dialog_usage_of_limit, format(used), format(limit))
        row.findViewById<LinearProgressIndicator>(R.id.account_usage_progress).progress = (used * 100 / limit).coerceIn(0, 100).toInt()
        usageView.addView(row)
    }

    private fun showChangePassword() {
        val view = layoutInflater.inflate(R.layout.dialog_account_password, null)
        val currentView = view.findViewById<TextInputEditText>(R.id.account_password_current)
        val newView = view.findViewById<TextInputEditText>(R.id.account_password_new)
        val confirmView = view.findViewById<TextInputEditText>(R.id.account_password_confirm)
        val errorView = view.findViewById<TextView>(R.id.account_password_error)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.account_dialog_password_button)
            .setView(view)
            .setPositiveButton(R.string.account_dialog_password_button, null) // Set below, so errors don't close the dialog
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.setOnClickListener {
                val current = currentView.text?.toString() ?: ""
                val new = newView.text?.toString() ?: ""
                if (current.isEmpty() || new.isEmpty()) {
                    return@setOnClickListener
                } else if (new != (confirmView.text?.toString() ?: "")) {
                    errorView.setText(R.string.account_dialog_password_mismatch)
                    errorView.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                button.isEnabled = false
                errorView.visibility = View.GONE
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            accountManager.changePassword(current, new)
                        }
                        if (!isAdded) return@launch
                        Toast.makeText(requireContext(), R.string.account_dialog_password_changed, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    } catch (e: Exception) {
                        Log.w(TAG, "Changing password failed", e)
                        if (!isAdded) return@launch
                        val incorrect = (e as? AccountApi.ApiException)?.code == ERROR_CODE_PASSWORD_INCORRECT
                        errorView.text = if (incorrect) {
                            getString(R.string.account_dialog_password_error_incorrect)
                        } else {
                            getString(R.string.account_dialog_password_error, e.message)
                        }
                        errorView.visibility = View.VISIBLE
                        button.isEnabled = true
                    }
                }
            }
        }
        dialog.show()
    }

    /**
     * Billing, access tokens, reservations and deleting the account are done in the web app.
     */
    private fun openWebApp() {
        val baseUrl = accountManager.baseUrl() ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, "$baseUrl/account".toUri()))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "Unable to open $baseUrl/account", e)
        }
    }

    private fun confirmLogout() {
        val view = layoutInflater.inflate(R.layout.dialog_account_logout, null)
        val removeTopicsView = view.findViewById<CheckBox>(R.id.account_logout_remove_topics)
        view.findViewById<TextView>(R.id.account_logout_message).text =
            getString(R.string.account_dialog_logout_confirm_message, accountManager.baseUrl())
        MaterialAlertDialogBuilder(requireContext())
            .setView(view)
            .setPositiveButton(R.string.account_dialog_logout_button) { _, _ ->
                val removeTopics = removeTopicsView.isChecked
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        accountManager.logout(removeTopics)
                    }
                    listener.onAccountChanged()
                    if (!isAdded) return@launch
                    loadServerConfig(delayMillis = 0)
                    updateView()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    companion object {
        const val TAG = "NtfyAccountFragment"
        private const val SERVER_CONFIG_DELAY_MILLIS = 700L

        // These constants have corresponding values in the server codebase (server/errors.go, user/types.go)
        private const val ERROR_CODE_PASSWORD_INCORRECT = 40026
        private const val ERROR_CODE_USER_EXISTS = 40901
        private const val ROLE_ADMIN = "admin"
        private const val EVERYONE_READ_WRITE = "read-write"
        private const val EVERYONE_READ_ONLY = "read-only"
        private const val EVERYONE_WRITE_ONLY = "write-only"
    }
}
