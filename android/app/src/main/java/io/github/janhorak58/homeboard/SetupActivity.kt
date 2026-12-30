package io.github.janhorak58.homeboard

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

/** One screen where the user enters the server address. */
class SetupActivity : Activity() {
    private lateinit var address: EditText
    private lateinit var connect: Button
    private lateinit var error: TextView
    private lateinit var progress: View
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Edge.enable(this)
        setContentView(R.layout.activity_setup)
        Edge.pad(findViewById(R.id.root))
        address = findViewById(R.id.address)
        connect = findViewById(R.id.connect)
        error = findViewById(R.id.error)
        progress = findViewById(R.id.progress)
        findViewById<TextView>(R.id.version).text = getString(R.string.setup_version, BuildConfig.VERSION_NAME)

        if (savedInstanceState == null) Prefs.baseUrl(this)?.let { address.setText(it) }
        address.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) {
                connect()
                true
            } else {
                false
            }
        }
        connect.setOnClickListener { connect() }
    }

    private fun showError(message: String?) {
        error.visibility = if (message == null) View.GONE else View.VISIBLE
        error.text = message
    }

    private fun setBusy(on: Boolean) {
        busy = on
        connect.isEnabled = !on
        address.isEnabled = !on
        progress.visibility = if (on) View.VISIBLE else View.GONE
    }

    private fun connect() {
        if (busy) return
        showError(null)
        val base = when (val r = UrlRules.normalizeServer(address.text.toString(), BuildConfig.DEBUG)) {
            is UrlRules.Normalized.Ok -> r.base
            is UrlRules.Normalized.Bad -> {
                showError(
                    getString(
                        when (r.reason) {
                            UrlRules.Reason.EMPTY -> R.string.err_empty
                            UrlRules.Reason.INVALID -> R.string.err_invalid
                            UrlRules.Reason.NOT_HTTPS -> R.string.err_not_https
                            UrlRules.Reason.USERINFO -> R.string.err_userinfo
                        },
                    ),
                )
                return
            }
        }
        address.setText(base)
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(address.windowToken, 0)
        setBusy(true)
        Thread({
            val failure = Health.check(base)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                setBusy(false)
                if (failure != null) showError(getString(failure)) else saveAndOpen(base)
            }
        }, "homeboard-health").start()
    }

    private fun saveAndOpen(base: String) {
        Prefs.setBaseUrl(this, base)
        Widgets.updateAll(this)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}
