/*
 * Copyright (c) 2026  AVNC provider contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.ui.provider

import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.gaurav.avnc.App
import com.gaurav.avnc.R
import com.gaurav.avnc.databinding.ActivityProviderBinding
import com.gaurav.avnc.databinding.ProviderListItemBinding
import com.gaurav.avnc.provider.ProviderMachine
import com.gaurav.avnc.provider.ProviderRegistry
import com.gaurav.avnc.provider.ProviderRepository
import com.gaurav.avnc.provider.ProviderSecrets
import com.gaurav.avnc.provider.ProviderSettings
import com.gaurav.avnc.provider.SshAuthMode
import com.gaurav.avnc.provider.StoredProvider
import com.gaurav.avnc.provider.instabox.ProviderHttpException
import com.gaurav.avnc.provider.providerErrorMessage
import com.gaurav.avnc.ui.vnc.createProviderVncIntent
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Local settings are separate from AVNC's exportable, ordinary Room profiles. */
class ProviderActivity : AppCompatActivity() {
    private lateinit var binding: ActivityProviderBinding
    private lateinit var repository: ProviderRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!providerStorageSupported) return showUnsupportedStorage()
        repository = (application as App).providerRepository
        enableEdgeToEdge()
        binding = ActivityProviderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.title = getString(R.string.provider_connections_title)
        binding.connections.layoutManager = LinearLayoutManager(this)
        binding.connections.adapter = Adapter(
                onConnect = { startActivity(createProviderVncIntent(this, it)) },
                onEdit = { startActivity(ProviderEditorActivity.intent(this, it)) },
                onDelete = ::confirmDelete)
        binding.add.contentDescription = getString(R.string.provider_add)
        binding.add.setOnClickListener { chooseConnector() }
        lifecycleScope.launch {
            repository.observe().collect { showRecords(it) }
        }
    }

    private fun showRecords(records: List<StoredProvider>) {
        binding.empty.isVisible = records.isEmpty()
        (binding.connections.adapter as Adapter).replace(records)
    }

    private fun chooseConnector() {
        val connectors = arrayOf(ProviderRegistry.INSTABOX_COMPATIBLE, ProviderRegistry.FREESTYLE, ProviderRegistry.MANUAL)
        AlertDialog.Builder(this).setTitle(R.string.provider_connector_title)
                .setItems(connectors.map(::connectorLabel).toTypedArray()) { _, index ->
                    val defaults = repository.defaults(connectors[index])
                    startActivity(ProviderEditorActivity.intent(this, connector = connectors[index],
                            sshHost = defaults.sshHost))
                }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun confirmDelete(id: String) {
        AlertDialog.Builder(this).setTitle(R.string.provider_delete_title)
                .setMessage(R.string.provider_delete_message)
                .setPositiveButton(R.string.provider_delete) { _, _ ->
                    lifecycleScope.launch {
                        try { repository.delete(id) } catch (e: CancellationException) { throw e }
                        catch (error: Exception) {
                            Toast.makeText(this@ProviderActivity, providerErrorMessage(error), Toast.LENGTH_LONG).show()
                        }
                    }
                }.setNegativeButton(android.R.string.cancel, null).show()
    }

    class Adapter(private val onConnect: (String) -> Unit, private val onEdit: (String) -> Unit,
                  private val onDelete: (String) -> Unit) : RecyclerView.Adapter<Adapter.Holder>() {
        private var records = emptyList<StoredProvider>()
        fun replace(records: List<StoredProvider>) {
            val previous = this.records
            this.records = records
            if (previous != records) notifyDataSetChanged()
        }

        class Holder(val binding: ProviderListItemBinding) : RecyclerView.ViewHolder(binding.root)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                Holder(ProviderListItemBinding.inflate(layoutInflater(parent), parent, false))

        private fun layoutInflater(parent: ViewGroup) = android.view.LayoutInflater.from(parent.context)
        override fun getItemCount() = records.size
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = records[position]
            holder.binding.providerName.text = item.settings.label
            holder.binding.providerSummary.text = "${connectorLabel(item.settings.connector)}\n" +
                    item.settings.machineId.ifBlank { item.settings.sshHost }
            holder.binding.connect.setOnClickListener { onConnect(item.settings.id) }
            holder.binding.edit.setOnClickListener { onEdit(item.settings.id) }
            holder.binding.edit.contentDescription = holder.itemView.context.getString(R.string.provider_edit)
            holder.binding.delete.setOnClickListener { onDelete(item.settings.id) }
        }
    }
}

/**
 * Shares service-level defaults with provider discovery. Secrets are never stored in Intent or saved-instance-state.
 * No secrets are logged or rendered in machine selection/error labels.
 */
class ProviderEditorActivity : AppCompatActivity() {
    private lateinit var repository: ProviderRepository
    private var id: String? = null
    private var secrets = ProviderSecrets()
    private lateinit var fields: LinearLayout
    private lateinit var connector: Spinner
    private lateinit var auth: Spinner
    private lateinit var discoverButton: Button
    private lateinit var status: TextView
    private lateinit var protocolNote: TextView
    private lateinit var sshHeading: TextView
    private lateinit var desktopHeading: TextView
    private lateinit var desktopNote: TextView
    private val inputs = linkedMapOf<String, EditText>()
    private val connectors = listOf(ProviderRegistry.INSTABOX_COMPATIBLE, ProviderRegistry.FREESTYLE, ProviderRegistry.MANUAL)
    private val authModes = listOf(SshAuthMode.SSH_AUTH_TOKEN, SshAuthMode.PASSWORD, SshAuthMode.PRIVATE_KEY)
    private var connectorListenerEnabled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!providerStorageSupported) return showUnsupportedStorage()
        repository = (application as App).providerRepository
        id = intent.getStringExtra(EXTRA_ID)
        buildForm(repository.defaults(intent.getStringExtra(EXTRA_CONNECTOR) ?: ProviderRegistry.INSTABOX_COMPATIBLE))
        if (id != null) lifecycleScope.launch {
            try {
                val saved = repository.read(id ?: return@launch)
                populate(saved.settings, saved.secrets)
            } catch (e: CancellationException) { throw e }
            catch (error: Exception) {
                setError(providerErrorMessage(error))
                finish()
            }
        }
    }

    private fun buildForm(settings: ProviderSettings) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(MaterialToolbar(this).apply {
            title = getString(if (id == null) R.string.provider_new else R.string.provider_edit_title)
            setNavigationOnClickListener { finish() }
        })
        fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (resources.displayMetrics.density * 16).toInt()
            setPadding(padding, padding, padding, padding)
        }
        root.addView(ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(fields)
        })
        setContentView(root)

        note(R.string.provider_intro)
        field("label", R.string.provider_name, settings.label)
        connector = choice(R.string.provider_connector, connectors.map { connectorLabel(it) }, connectors.indexOf(settings.connector))
        field("apiBaseUrl", R.string.provider_api_url, settings.apiBaseUrl, InputType.TYPE_TEXT_VARIATION_URI)
        field("apiKey", R.string.provider_api_key, "", secret = true)
        field("machineId", R.string.provider_machine_id, settings.machineId)
        discoverButton = button(R.string.provider_discover) { discover() }
        protocolNote = note(R.string.provider_discover_help)

        if (intent.getStringExtra(EXTRA_CONNECTOR) == ProviderRegistry.FREESTYLE) {
            inputs["apiBaseUrl"]?.setText(settings.apiBaseUrl)
            inputs["sshHost"]?.setText(intent.getStringExtra(EXTRA_SSH_HOST) ?: settings.sshHost)
            connector.setSelection(connectors.indexOf(ProviderRegistry.FREESTYLE))
        }
        sshHeading = note(R.string.provider_ssh_gateway)
        field("sshHost", R.string.provider_ssh_host, intent.getStringExtra(EXTRA_SSH_HOST) ?: settings.sshHost)
        numericField("sshPort", R.string.provider_ssh_port, settings.sshPort)
        auth = choice(R.string.provider_ssh_auth, authModes.map { mode ->
            getString(when (mode) {
                SshAuthMode.SSH_AUTH_TOKEN -> R.string.provider_auth_token
                SshAuthMode.PASSWORD -> R.string.provider_auth_password
                SshAuthMode.PRIVATE_KEY -> R.string.provider_auth_key
            })
        }, authModes.indexOf(settings.sshAuthMode))
        field("sshUsername", R.string.provider_ssh_username, settings.sshUsername)
        field("token", R.string.provider_ssh_token, "", secret = true)
        field("sshPassword", R.string.provider_ssh_password, "", secret = true)
        field("privateKey", R.string.provider_private_key, "", secret = true, multiline = true)
        field("vncPassword", R.string.provider_vnc_password, "", secret = true)
        field("hostKeyFingerprint", R.string.provider_host_key_fingerprint, settings.hostKeyFingerprint)
        field("vncHost", R.string.provider_vnc_host, settings.vncHost)
        numericField("vncPort", R.string.provider_vnc_port, settings.vncPort)
        desktopHeading = note(R.string.provider_desktop)
        desktopNote = note(R.string.provider_foreground_notice)
        numericField("width", R.string.provider_width, settings.width)
        numericField("height", R.string.provider_height, settings.height)
        note(R.string.provider_foreground_notice)
        fields.addView(button(R.string.provider_connect) { save(connect = true) })
        fields.addView(button(R.string.provider_save) { save(connect = false) })
        status = TextView(this).apply {
            contentDescription = getString(R.string.provider_notification_channel)
            isVisible = false
            fields.addView(this)
        }
        connectorListenerEnabled = true
        connector.onItemSelectedListener = selected { updateConnector() }
        auth.onItemSelectedListener = selected { updateVisibility() }
        updateVisibility()
    }

    private fun populate(settings: ProviderSettings, savedSecrets: ProviderSecrets) {
        connectorListenerEnabled = false
        connector.setSelection(connectors.indexOf(settings.connector))
        auth.setSelection(authModes.indexOf(settings.sshAuthMode))
        connectorListenerEnabled = true
        secrets = savedSecrets
        val values = mapOf(
                "label" to settings.label, "apiBaseUrl" to settings.apiBaseUrl,
                "apiKey" to savedSecrets.apiKey.orEmpty(), "machineId" to settings.machineId,
                "sshHost" to settings.sshHost, "sshPort" to settings.sshPort.toString(),
                "sshUsername" to settings.sshUsername, "token" to savedSecrets.token.orEmpty(),
                "sshPassword" to savedSecrets.sshPassword.orEmpty(), "privateKey" to savedSecrets.privateKey.orEmpty(),
                "vncPassword" to savedSecrets.vncPassword.orEmpty(), "hostKeyFingerprint" to settings.hostKeyFingerprint,
                "vncHost" to settings.vncHost, "vncPort" to settings.vncPort.toString(),
                "width" to settings.width.toString(), "height" to settings.height.toString())
        values.forEach { (key, value) -> inputs[key]?.setText(value) }
        updateVisibility()
    }

    private fun updateConnector() {
        if (!connectorListenerEnabled) return
        // Instabox/Freestyle presets change only API defaults. Current credentials and all connector-specific
        // SSH/VNC/auth values are retained, then filtered by visibility and authentication mode.
        val choice = selectedConnector()
        val default = repository.defaults(choice)
        if (intent.getStringExtra(EXTRA_ID) == null) {
            inputs["apiBaseUrl"]?.setText(default.apiBaseUrl)
            if (choice == ProviderRegistry.FREESTYLE) inputs["sshHost"]?.setText(default.sshHost)
        }
        updateVisibility()
    }

    private fun updateVisibility() {
        val choice = selectedConnector()
        val manual = choice == ProviderRegistry.MANUAL
        val instabox = choice == ProviderRegistry.INSTABOX_COMPATIBLE
        show(!manual, "apiBaseUrl", "apiKey", "machineId")
        discoverButton.isVisible = !manual
        protocolNote.setText(when (choice) {
            ProviderRegistry.FREESTYLE -> R.string.provider_protocol_freestyle
            ProviderRegistry.INSTABOX_COMPATIBLE -> R.string.provider_protocol_instabox
            ProviderRegistry.MANUAL -> R.string.provider_protocol_manual
            else -> R.string.provider_protocol_instabox
        })
        show(!instabox, "sshHost", "sshPort", "sshUsername")
        sshHeading.isVisible = true
        (auth.parent as? View)?.isVisible = manual
        val mode = selectedAuth()
        show(manual && mode == SshAuthMode.SSH_AUTH_TOKEN, "token")
        show(manual && mode == SshAuthMode.PASSWORD, "sshPassword")
        show(manual && mode == SshAuthMode.PRIVATE_KEY, "privateKey")
        show(instabox, "width", "height")
        desktopHeading.isVisible = instabox
        desktopNote.setText(if (instabox) R.string.provider_desktop_auto else R.string.provider_desktop_user)
        desktopNote.isVisible = !manual
    }

    private fun save(connect: Boolean) = perform {
        setStatus(R.string.provider_saving)
        val settings = validatedSettings()
        val savedId = repository.save(settings, currentSecrets())
        id = savedId
        if (connect) {
            startActivity(createProviderVncIntent(this@ProviderEditorActivity, savedId))
            finish()
        } else {
            Toast.makeText(this@ProviderEditorActivity, R.string.provider_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun discover() = perform {
        setStatus(R.string.provider_discovering)
        val settings = validatedSettings()
        require(settings.connector != ProviderRegistry.MANUAL) { getString(R.string.provider_manual_no_discovery) }
        if (settings.connector == ProviderRegistry.FREESTYLE)
            require(settings.machineId.isNotBlank()) { getString(R.string.provider_freestyle_slug_required) }
        val machines = repository.discover(settings, currentSecrets())
        if (machines.isEmpty()) {
            setStatus(R.string.provider_no_machines)
            Snackbar.make(fields, R.string.provider_no_machines, Snackbar.LENGTH_LONG).show()
        } else choiceMachine(machines)
    }

    private fun choiceMachine(machines: List<ProviderMachine>) {
        if (machines.size == 1) {
            inputs["machineId"]?.setText(machines.single().id)
            setStatus(R.string.provider_machine_selected)
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.provider_select_machine)
                .setItems(machines.map { "${it.label} (${it.state})" }.toTypedArray()) { _, i ->
                    inputs["machineId"]?.setText(machines[i].id)
                }.setNegativeButton(android.R.string.cancel, null).show()
        setStatus(R.string.provider_machine_choice)
    }

    private fun validatedSettings(): ProviderSettings {
        val result = ProviderSettings(id = id ?: "default", label = text("label"), connector = selectedConnector(),
                apiBaseUrl = text("apiBaseUrl"), machineId = text("machineId"), sshHost = text("sshHost"),
                sshPort = port("sshPort", R.string.provider_ssh_port_invalid), sshUsername = text("sshUsername"),
                sshAuthMode = selectedAuth(), hostKeyFingerprint = text("hostKeyFingerprint"),
                vncHost = text("vncHost"), vncPort = port("vncPort", R.string.provider_vnc_port_invalid),
                width = number("width"), height = number("height"))
        if (result.connector != ProviderRegistry.MANUAL)
            require(result.machineId.isNotBlank()) { getString(R.string.provider_machine_required) }
        require(result.connector == ProviderRegistry.INSTABOX_COMPATIBLE || result.sshHost.isNotBlank()) {
            getString(R.string.provider_ssh_host_required)
        }
        require(result.vncHost.isNotBlank()) { getString(R.string.provider_vnc_host_required) }
        return result
    }

    private fun currentSecrets() = ProviderSecrets(apiKey = secret("apiKey"), token = secret("token"),
            sshPassword = secret("sshPassword"), privateKey = secret("privateKey"), vncPassword = secret("vncPassword"))

    private fun selectedConnector() = connectors[connector.selectedItemPosition.coerceIn(connectors.indices)]
    private fun selectedAuth() = authModes[auth.selectedItemPosition.coerceIn(authModes.indices)]
    private fun port(key: String, message: Int) = matchNumber(key).also { require(it in 1..65535) { getString(message) } }
    private fun number(key: String) = matchNumber(key).also { require(it in 256..8192) { getString(R.string.provider_desktop_size_invalid) } }
    private fun matchNumber(key: String) = text(key).toIntOrNull()
            ?: throw IllegalArgumentException(getString(R.string.provider_invalid_number))

    private fun text(key: String) = inputs[key]?.text?.toString().orEmpty().trim()
    private fun secret(key: String) = inputs[key]?.text?.toString().orEmpty().ifBlank { null }
    private fun show(visible: Boolean, vararg keys: String) {
        keys.forEach { key -> inputs[key]?.let { input -> (input.parent as? View)?.isVisible = visible } }
    }

    private fun field(key: String, hint: Int, initial: String, inputType: Int = InputType.TYPE_CLASS_TEXT,
                      secret: Boolean = false, multiline: Boolean = false) {
        val wrapper = TextInputLayout(this).apply {
            setHint(hint)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        inputs[key] = TextInputEditText(wrapper.context).apply {
            tag = key
            id = View.generateViewId()
            setText(initial)
            contentDescription = getString(hint)
            this.inputType = (if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else inputType) or
                    if (secret) InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else 0
            if (multiline) setHorizontallyScrolling(false)
            if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            wrapper.addView(this)
        }
        fields.addView(wrapper)
    }

    private fun numericField(key: String, hint: Int, value: Int) = field(key, hint, value.toString(), InputType.TYPE_CLASS_NUMBER)

    private fun choice(hint: Int, labels: List<String>, selected: Int): Spinner = Spinner(this).apply {
        contentDescription = getString(hint)
        adapter = ArrayAdapter(this@ProviderEditorActivity, android.R.layout.simple_spinner_item,
                labels).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        setSelection(selected.coerceIn(0, (labels.size - 1).coerceAtLeast(0)))
        fields.addView(this)
    }

    private fun button(label: Int, action: () -> Unit) = Button(this).apply {
        setText(label)
        setOnClickListener { action() }
    }

    private fun note(label: Int) = TextView(this).apply { setText(label) }.also(fields::addView)

    private fun perform(action: suspend () -> Unit) = lifecycleScope.launch {
        try { action() }
        catch (error: CancellationException) { throw error }
        catch (error: ProviderHttpException) { setError(getString(R.string.provider_error, error.status)) }
        catch (error: Exception) { setError(providerErrorMessage(error)) }
    }

    private fun setStatus(message: Int) { status.setText(message); status.isVisible = true }
    private fun setError(message: String) { status.text = message; status.isVisible = true }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_CONNECTOR = "connector"
        const val EXTRA_SSH_HOST = "ssh_host"
        fun intent(activity: AppCompatActivity, id: String? = null, connector: String? = null,
                   sshHost: String? = null) = android.content.Intent(activity, ProviderEditorActivity::class.java)
                .putExtra(EXTRA_ID, id).putExtra(EXTRA_CONNECTOR, connector)
                .putExtra(EXTRA_SSH_HOST, sshHost)
    }
}

private val providerStorageSupported get() = Build.VERSION.SDK_INT >= 23

private fun AppCompatActivity.showUnsupportedStorage() {
    AlertDialog.Builder(this).setTitle(R.string.provider_connections_title)
            .setMessage(R.string.provider_old_android).setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }.show()
}

private fun selected(callback: () -> Unit) = object : AdapterView.OnItemSelectedListener {
    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = callback()
    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
}

fun connectorLabel(connector: String) = when (connector) {
    ProviderRegistry.FREESTYLE -> "Freestyle API (identity + grant + token)"
    ProviderRegistry.MANUAL -> "Manual/custom SSH-VNC (no API calls)"
    else -> "Instabox-compatible API"
}
