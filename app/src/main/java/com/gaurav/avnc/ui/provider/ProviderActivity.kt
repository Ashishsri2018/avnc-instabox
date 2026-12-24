/*
 * Copyright (c) 2026  AVNC provider contributors. SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.ui.provider

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.View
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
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
import com.gaurav.avnc.provider.providerErrorMessage
import com.gaurav.avnc.ui.vnc.createProviderVncIntent
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.textfield.TextInputEditText
import androidx.recyclerview.widget.RecyclerView
import android.view.LayoutInflater
import android.view.ViewGroup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Saved provider IDs are deliberately different from AVNC's Room profile IDs. */
class ProviderActivity : AppCompatActivity() {
    private lateinit var binding: ActivityProviderBinding
    private lateinit var repository: ProviderRepository
    private var observer: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!providerStorageSupported) {
            showUnsupportedStorage()
            return
        }
        repository = ProviderRepository(this)
        enableEdgeToEdge()
        binding = ActivityProviderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.connections.layoutManager = LinearLayoutManager(this)
        binding.connections.adapter = Adapter(
                onConnect = { startActivity(createProviderVncIntent(this, it)) },
                onEdit = { startActivity(android.content.Intent(this, ProviderEditorActivity::class.java).putExtra("id", it)) },
                onDelete = ::confirmDelete)
        binding.add.setOnClickListener { chooseConnector() }
        observer = lifecycleScope.launch {
            repository.observe().collect { showRecords(it) }
        }
    }

    override fun onDestroy() {
        observer?.cancel()
        super.onDestroy()
    }

    private fun showRecords(records: List<StoredProvider>) {
        binding.empty.isVisible = records.isEmpty()
        (binding.connections.adapter as Adapter).replace(records)
    }

    private fun chooseConnector() {
        val connectors = arrayOf(ProviderRegistry.INSTABOX_COMPATIBLE, ProviderRegistry.FREESTYLE, ProviderRegistry.MANUAL)
        AlertDialog.Builder(this).setTitle("Connection provider")
                .setItems(connectors.map(::connectorLabel).toTypedArray()) { _, index ->
                    with(repository.defaults(connectors[index])) {
                        startActivity(android.content.Intent(this@ProviderActivity, ProviderEditorActivity::class.java)
                                .putExtra("connector", connector))
                    }
                }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun confirmDelete(id: String) {
        AlertDialog.Builder(this).setTitle("Delete local connection?")
                .setMessage("API credentials and cached tokens are deleted from this device. The remote machine is not stopped or deleted; an inactive expired Freestyle token expires on its own.")
                .setPositiveButton("Delete local data") { _, _ ->
                    lifecycleScope.launch { runCatching { repository.delete(id) }.onFailure { Toast.makeText(this@ProviderActivity, providerErrorMessage(it), Toast.LENGTH_LONG).show() } }
                }.setNegativeButton(android.R.string.cancel, null).show()
    }

    class Adapter(private val onConnect: (String) -> Unit, private val onEdit: (String) -> Unit, private val onDelete: (String) -> Unit) :
            RecyclerView.Adapter<Adapter.Holder>() {
        private var records = listOf<StoredProvider>()
        fun replace(records: List<StoredProvider>) { this.records = records; notifyDataSetChanged() }
        class Holder(val binding: ProviderListItemBinding) : RecyclerView.ViewHolder(binding.root)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(ProviderListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        override fun getItemCount() = records.size
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = records[position]
            holder.binding.providerName.text = item.settings.label
            holder.binding.providerSummary.text = "${connectorLabel(item.settings.connector)}\n${item.settings.machineId.ifBlank { item.settings.sshHost }}"
            holder.binding.connect.setOnClickListener { onConnect(item.settings.id) }
            holder.binding.edit.setOnClickListener { onEdit(item.settings.id) }
            holder.binding.delete.setOnClickListener { onDelete(item.settings.id) }
        }
    }
}

/** Form inputs populate the encrypted repository; this editor exports nothing through saved state. */
class ProviderEditorActivity : AppCompatActivity() {
    private lateinit var repository: ProviderRepository
    private var id: String? = null
    private var secrets = ProviderSecrets()
    private var connector = ProviderRegistry.INSTABOX_COMPATIBLE
    private lateinit var fields: LinearLayout
    private val inputs = linkedMapOf<String, EditText>()
    private lateinit var spinner: Spinner
    private lateinit var authSpinner: Spinner
    private lateinit var discoverButton: Button
    private lateinit var status: TextView
    private val connectors = listOf(ProviderRegistry.INSTABOX_COMPATIBLE, ProviderRegistry.FREESTYLE, ProviderRegistry.MANUAL)
    private val authModes = listOf(SshAuthMode.SSH_AUTH_TOKEN, SshAuthMode.PASSWORD, SshAuthMode.PRIVATE_KEY)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!providerStorageSupported) {
            showUnsupportedStorage()
            return
        }
        repository = ProviderRepository(this)
        id = intent.getStringExtra("id")
        connector = intent.getStringExtra("connector") ?: connector
        buildForm(repository.defaults(connector))
        if (id != null) lifecycleScope.launch {
            runCatching { repository.read(id ?: return@launch) }
                    .onSuccess { populate(it.settings, it.secrets) }
                    .onFailure { Toast.makeText(this@ProviderEditorActivity, providerErrorMessage(it), Toast.LENGTH_LONG).show(); finish() }
        }
    }

    private fun buildForm(settings: ProviderSettings) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = MaterialToolbar(this).apply {
            title = if (id == null) "Add provider connection" else "Edit provider connection"
            setNavigationOnClickListener { finish() }
        }
        root.addView(toolbar)
        val scroll = ScrollView(this)
        fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (resources.displayMetrics.density * 16).toInt()
            setPadding(padding, padding, padding, padding)
        }
        scroll.addView(fields)
        root.addView(scroll)
        setContentView(root)
        field("label", "Connection name", settings.label)
        spinner = choice("Provider connector", connectors.map(::connectorLabel), connectors.indexOf(connector))
        field("apiBaseUrl", "API base URL (HTTPS)", settings.apiBaseUrl, InputType.TYPE_TEXT_VARIATION_URI)
        field("apiKey", "Provider API key (never bundled in the app)", "", password = true)
        field("machineId", "Machine ID, or Freestyle VM slug", settings.machineId)
        discoverButton = button("Discover machine / resolve VM") { discover() }
        fields.addView(discoverButton)
        note("Every provider has its own protocol. Instabox also installs/starts its desktop. Freestyle requires VNC already installed and running in the VM; this app does not install Linux packages.")
        field("sshHost", "SSH gateway host (manual/Freestyle)", settings.sshHost)
        field("sshPort", "SSH gateway port", settings.sshPort.toString(), InputType.TYPE_CLASS_NUMBER)
        authSpinner = choice("Manual SSH authentication", authModes.map {
            when (it) {
                SshAuthMode.SSH_AUTH_TOKEN -> "Token as exact SSH username (no password)"
                SshAuthMode.PASSWORD -> "Password"
                SshAuthMode.PRIVATE_KEY -> "Private key"
            }
        }, authModes.indexOf(settings.sshAuthMode))
        field("sshUsername", "SSH username for password/key auth, or Freestyle Linux user (default root)", settings.sshUsername)
        field("token", "Manual SSH token / full username (for Freestyle: VM_ID+root:token)", "", password = true)
        field("sshPassword", "SSH password", "", password = true)
        field("privateKey", "Paste private key; never accepted from an API", "", password = true)
        field("vncPassword", "VNC server password (optional)", "", password = true)
        field("hostKeyFingerprint", "SSH host-key SHA256 pin (optional; otherwise explicit trust)", settings.hostKeyFingerprint)
        field("vncHost", "VNC target inside the machine", settings.vncHost)
        field("vncPort", "VNC target port (normally 5901)", settings.vncPort.toString(), InputType.TYPE_CLASS_NUMBER)
        field("width", "Instabox desktop width", settings.width.toString(), InputType.TYPE_CLASS_NUMBER)
        field("height", "Instabox desktop height", settings.height.toString(), InputType.TYPE_CLASS_NUMBER)
        fields.addView(button("Save and connect") { save(connect = true) })
        fields.addView(button("Save encrypted connection") { save(connect = false) })
        status = TextView(this)
        fields.addView(status)
        updateVisibility()
        spinner.onItemSelectedListener = selected {
            connector = connectors[spinner.selectedItemPosition]
            providerDefaults(connector)
            updateVisibility()
        }
        authSpinner.onItemSelectedListener = selected { updateVisibility() }
    }

    private fun populate(settings: ProviderSettings, savedSecrets: ProviderSecrets) {
        connector = settings.connector
        secrets = savedSecrets
        spinner.setSelection(connectors.indexOf(connector))
        authSpinner.setSelection(authModes.indexOf(settings.sshAuthMode))
        for ((key, value) in mapOf(
                "label" to settings.label, "apiBaseUrl" to settings.apiBaseUrl, "apiKey" to savedSecrets.apiKey.orEmpty(),
                "machineId" to settings.machineId, "sshHost" to settings.sshHost, "sshPort" to settings.sshPort.toString(),
                "sshUsername" to settings.sshUsername, "token" to savedSecrets.token.orEmpty(),
                "sshPassword" to savedSecrets.sshPassword.orEmpty(), "privateKey" to savedSecrets.privateKey.orEmpty(),
                "vncPassword" to savedSecrets.vncPassword.orEmpty(), "hostKeyFingerprint" to settings.hostKeyFingerprint,
                "vncHost" to settings.vncHost, "vncPort" to settings.vncPort.toString(),
                "width" to settings.width.toString(), "height" to settings.height.toString())) inputs[key]?.setText(value)
        updateVisibility()
    }

    private fun save(connect: Boolean) {
        perform {
            setProgress("Saving encrypted connection…")
            val settings = settings()
            repository.save(settings, currentSecrets()).also { id = it }
            if (connect) { startActivity(createProviderVncIntent(this@ProviderEditorActivity, id!!)); finish() }
            else { Toast.makeText(this, "Connection saved", Toast.LENGTH_SHORT).show(); finish() }
        }
    }

    private fun discover() {
        perform {
            setProgress("Discovering machine…")
            val settings = settings()
            require(settings.connector != ProviderRegistry.MANUAL) { "Manual connections make no API calls" }
            if (settings.connector == ProviderRegistry.FREESTYLE) require(settings.machineId.isNotBlank()) { "Enter a Freestyle VM slug or ID to resolve" }
            val machines = repository.discover(settings, currentSecrets())
            if (machines.isEmpty()) { setProgress("No machines returned; enter its ID manually."); return@perform }
            choiceMachine(machines)
        }
    }

    private fun choiceMachine(machines: List<ProviderMachine>) {
        if (machines.size == 1) { inputs["machineId"]?.setText(machines.single().id); setProgress("Machine selected"); return }
        AlertDialog.Builder(this).setTitle("Select a machine")
                .setItems(machines.map { "${it.label} (${it.state})" }.toTypedArray()) { _, i -> inputs["machineId"]?.setText(machines[i].id) }
                .setNegativeButton(android.R.string.cancel, null).show()
        setProgress("Select the returned VM/machine ID. Freestyle grants always use its resolved ID.")
    }

    private fun settings() = ProviderSettings(
            id = id ?: "default", label = text("label"), connector = connector,
            apiBaseUrl = text("apiBaseUrl"), machineId = text("machineId"), sshHost = text("sshHost"),
            sshPort = text("sshPort").toInt(), sshUsername = text("sshUsername"),
            sshAuthMode = authModes[authSpinner.selectedItemPosition], hostKeyFingerprint = text("hostKeyFingerprint"),
            vncHost = text("vncHost"), vncPort = text("vncPort").toInt(), width = text("width").toInt(), height = text("height").toInt())

    private fun currentSecrets() = ProviderSecrets(apiKey = text("apiKey"), token = text("token"),
            sshPassword = text("sshPassword"), privateKey = text("privateKey"), vncPassword = text("vncPassword"))

    private fun updateVisibility() {
        val manual = connector == ProviderRegistry.MANUAL
        val insta = connector == ProviderRegistry.INSTABOX_COMPATIBLE
        listOf("apiBaseUrl", "apiKey", "machineId").forEach { inputs[it]?.isVisible = !manual }
        discoverButton.isVisible = !manual
        inputs["sshHost"]?.isVisible = !insta
        inputs["sshPort"]?.isVisible = !insta
        authSpinner.isVisible = manual
        listOf("token", "sshPassword", "privateKey").forEach { inputs[it]?.isVisible = manual }
        inputs["sshUsername"]?.isVisible = !insta
        listOf("width", "height").forEach { inputs[it]?.isVisible = insta }
        if (manual) {
            val mode = authModes[authSpinner.selectedItemPosition.coerceIn(authModes.indices)]
            inputs["sshUsername"]?.isVisible = mode != SshAuthMode.SSH_AUTH_TOKEN || connector == ProviderRegistry.FREESTYLE
            inputs["token"]?.isVisible = mode == SshAuthMode.SSH_AUTH_TOKEN
            inputs["sshPassword"]?.isVisible = mode == SshAuthMode.PASSWORD
            inputs["privateKey"]?.isVisible = mode == SshAuthMode.PRIVATE_KEY
        }
    }

    private fun providerDefaults(connector: String) {
        if (connector == ProviderRegistry.FREESTYLE) {
            if (inputs["sshHost"]?.text?.toString()?.isBlank() == true) inputs["sshHost"]?.setText("beta-ssh.freestyle.sh")
            if (inputs["apiBaseUrl"]?.text?.toString()?.contains("instabox", true) == true)
                inputs["apiBaseUrl"]?.setText("https://api.freestyle.sh")
        } else if (connector == ProviderRegistry.INSTABOX_COMPATIBLE) inputs["apiBaseUrl"]?.setText("https://api.instabox.sh")
    }

    private fun perform(action: suspend () -> Unit) = lifecycleScope.launch {
        try { action() }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) { setProgress(providerErrorMessage(error)) }
    }
    private fun setProgress(message: String) { status.text = message }
    private fun text(key: String) = inputs[key]?.text?.toString().orEmpty().trim().let { if (key == "privateKey") it.trimIndent() else it }
    private fun field(key: String, hint: String, initial: String? = null, inputType: Int = InputType.TYPE_CLASS_TEXT, password: Boolean = false) {
        inputs[key] = TextInputEditText(this).apply {
            this.hint = hint; contentDescription = hint; setText(initial.orEmpty())
            this.inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else inputType
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            fields.addView(this)
        }
    }
    private fun choice(hint: String, labels: List<String>, selected: Int): Spinner = Spinner(this).apply {
        contentDescription = hint; adapter = ArrayAdapter(this@ProviderEditorActivity, android.R.layout.simple_spinner_dropdown_item, labels)
        setSelection(selected.coerceAtLeast(0)); fields.addView(this)
    }
    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; setOnClickListener { action() } }
    private fun note(label: String) { fields.addView(TextView(this).apply { text = label }) }
    private fun selected(callback: () -> Unit) = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = callback()
        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }
}

private val providerStorageSupported get() = android.os.Build.VERSION.SDK_INT >= 23

private fun AppCompatActivity.showUnsupportedStorage() {
    AlertDialog.Builder(this)
            .setTitle(R.string.provider_connections_title)
            .setMessage(R.string.provider_old_android)
            .setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
            .show()
}

fun connectorLabel(connector: String) = when (connector) {
    ProviderRegistry.INSTABOX_COMPATIBLE -> "Instabox-compatible API"
    ProviderRegistry.FREESTYLE -> "Freestyle API (identity + grant + token)"
    else -> "Manual/custom SSH-VNC (no API calls)"
}
