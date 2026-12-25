/*
 * Copyright (c) 2026  AVNC provider contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.ui.provider

import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.gaurav.avnc.App
import com.gaurav.avnc.R
import com.gaurav.avnc.databinding.ActivityProviderBinding
import com.gaurav.avnc.databinding.ActivityProviderEditorBinding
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
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
        binding.root.applySystemBarInsets()
        binding.toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.title = getString(R.string.provider_connections_title)
        binding.connections.layoutManager = LinearLayoutManager(this)
        binding.connections.adapter = Adapter(
                onConnect = { startActivity(createProviderVncIntent(this, it)) },
                onPause = ::pauseMachine,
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
        binding.connections.isVisible = records.isNotEmpty()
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

    private fun pauseMachine(id: String) {
        lifecycleScope.launch {
            try {
                Toast.makeText(this@ProviderActivity, R.string.provider_pausing, Toast.LENGTH_SHORT).show()
                val state = repository.pause(id)
                Toast.makeText(this@ProviderActivity,
                        getString(R.string.provider_machine_paused, state), Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (error: Exception) {
                Toast.makeText(this@ProviderActivity, providerErrorMessage(error), Toast.LENGTH_LONG).show()
            }
        }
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

    class Adapter(private val onConnect: (String) -> Unit, private val onPause: (String) -> Unit,
                  private val onEdit: (String) -> Unit, private val onDelete: (String) -> Unit) :
            RecyclerView.Adapter<Adapter.Holder>() {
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
            val context = holder.itemView.context
            holder.binding.providerName.text = item.settings.label
            val type = connectorShortLabel(item.settings.connector)
            val detail = item.settings.machineId.ifBlank { item.settings.sshHost }
            holder.binding.providerSummary.text = when {
                detail.isBlank() -> type
                item.settings.machineId.isBlank() -> "$type\n" + context.getString(R.string.provider_card_host, detail)
                else -> "$type\n" + context.getString(R.string.provider_card_machine, detail)
            }
            holder.binding.connect.setOnClickListener { onConnect(item.settings.id) }
            val canPause = item.settings.connector != ProviderRegistry.MANUAL &&
                    item.settings.machineId.isNotBlank()
            holder.binding.pause.isVisible = canPause
            holder.binding.pause.setOnClickListener { onPause(item.settings.id) }
            holder.binding.edit.setOnClickListener { onEdit(item.settings.id) }
            holder.binding.edit.contentDescription = context.getString(R.string.provider_edit)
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
    private lateinit var binding: ActivityProviderEditorBinding
    private val formState: ProviderEditorViewModel by viewModels()
    private var id: String? = null
    private val inputs = linkedMapOf<String, EditText>()
    private val connectors = listOf(ProviderRegistry.INSTABOX_COMPATIBLE, ProviderRegistry.FREESTYLE, ProviderRegistry.MANUAL)
    private val authModes = listOf(SshAuthMode.SSH_AUTH_TOKEN, SshAuthMode.PASSWORD, SshAuthMode.PRIVATE_KEY)
    private var selectedConnectorIndex = 0
    private var selectedAuthIndex = 0
    private var advancedExpanded = false
    private var lastConnector = ""
    private var populating = false
    private var busy = false
    private var loading = false
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!providerStorageSupported) return showUnsupportedStorage()
        repository = (application as App).providerRepository
        enableEdgeToEdge()
        binding = ActivityProviderEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySystemBarInsets()
        id = intent.getStringExtra(EXTRA_ID)
        setupForm(repository.defaults(intent.getStringExtra(EXTRA_CONNECTOR) ?: ProviderRegistry.INSTABOX_COMPATIBLE))
        if (savedInstanceState != null) {
            loaded = savedInstanceState.getBoolean(KEY_LOADED, id == null)
            selectedConnectorIndex = savedInstanceState.getInt(KEY_CONNECTOR, selectedConnectorIndex)
                    .coerceIn(connectors.indices)
            selectedAuthIndex = savedInstanceState.getInt(KEY_AUTH, selectedAuthIndex)
                    .coerceIn(authModes.indices)
            binding.connectorInput.setText(connectorLabel(selectedConnector()), false)
            binding.authInput.setText(authLabel(selectedAuth()), false)
            lastConnector = selectedConnector()
            setAdvancedExpanded(savedInstanceState.getBoolean(KEY_ADVANCED, advancedExpanded))
            updateVisibility()
        } else if (id == null) {
            loaded = true
        }
        when {
            id != null && !loaded -> loadExisting()
            formState.draftCaptured -> restoreSecretDrafts()
            id != null && savedInstanceState != null -> loadStoredSecrets()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!loading) {
            SECRET_KEYS.forEach { key -> formState.secrets[key] = inputs[key]?.text?.toString().orEmpty() }
            formState.draftCaptured = true
        }
        outState.putInt(KEY_CONNECTOR, selectedConnectorIndex)
        outState.putInt(KEY_AUTH, selectedAuthIndex)
        outState.putBoolean(KEY_ADVANCED, advancedExpanded)
        outState.putBoolean(KEY_LOADED, loaded)
    }

    private fun loadExisting() {
        loading = true
        setControlsEnabled(false)
        lifecycleScope.launch {
            try {
                val saved = repository.read(id ?: return@launch)
                populate(saved.settings, saved.secrets)
                loaded = true
            } catch (e: CancellationException) { throw e }
            catch (error: Exception) {
                setError(providerErrorMessage(error))
                finish()
            } finally {
                loading = false
                if (!isFinishing) setControlsEnabled(!busy)
            }
        }
    }

    private fun loadStoredSecrets() {
        val providerId = id ?: return
        loading = true
        setControlsEnabled(false)
        lifecycleScope.launch {
            try {
                val saved = repository.read(providerId)
                if (saved.settings.connector == selectedConnector()) {
                    applySecrets(saved.secrets)
                }
            } catch (e: CancellationException) { throw e }
            catch (error: Exception) { setError(providerErrorMessage(error)) }
            finally {
                loading = false
                if (!isFinishing) setControlsEnabled(!busy)
            }
        }
    }

    private fun restoreSecretDrafts() {
        SECRET_KEYS.forEach { key -> inputs[key]?.setText(formState.secrets[key].orEmpty()) }
    }

    private fun applySecrets(secrets: ProviderSecrets) {
        binding.apiKeyInput.setText(secrets.apiKey.orEmpty())
        binding.tokenInput.setText(secrets.token.orEmpty())
        binding.sshPasswordInput.setText(secrets.sshPassword.orEmpty())
        binding.privateKeyInput.setText(secrets.privateKey.orEmpty())
        binding.vncPasswordInput.setText(secrets.vncPassword.orEmpty())
    }

    private fun setupForm(settings: ProviderSettings) {
        binding.toolbar.title = getString(if (this@ProviderEditorActivity.id == null)
            R.string.provider_new else R.string.provider_edit_title)
        binding.toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
        binding.toolbar.setNavigationOnClickListener { finish() }

        inputs["label"] = binding.connectionNameInput
        inputs["apiBaseUrl"] = binding.apiBaseUrlInput
        inputs["apiKey"] = binding.apiKeyInput
        inputs["machineId"] = binding.machineIdInput
        inputs["sshHost"] = binding.sshHostInput
        inputs["sshPort"] = binding.sshPortInput
        inputs["sshUsername"] = binding.sshUsernameInput
        inputs["token"] = binding.tokenInput
        inputs["sshPassword"] = binding.sshPasswordInput
        inputs["privateKey"] = binding.privateKeyInput
        inputs["vncPassword"] = binding.vncPasswordInput
        inputs["hostKeyFingerprint"] = binding.hostKeyFingerprintInput
        inputs["vncHost"] = binding.vncHostInput
        inputs["vncPort"] = binding.vncPortInput
        inputs["width"] = binding.widthInput
        inputs["height"] = binding.heightInput

        binding.connectionNameInput.setText(settings.label)
        binding.apiBaseUrlInput.setText(settings.apiBaseUrl)
        binding.sshHostInput.setText(intent.getStringExtra(EXTRA_SSH_HOST) ?: settings.sshHost)
        binding.sshPortInput.setText(settings.sshPort.toString())
        binding.sshUsernameInput.setText(settings.sshUsername)
        binding.hostKeyFingerprintInput.setText(settings.hostKeyFingerprint)
        binding.vncHostInput.setText(settings.vncHost)
        binding.vncPortInput.setText(settings.vncPort.toString())
        binding.widthInput.setText(settings.width.toString())
        binding.heightInput.setText(settings.height.toString())
        binding.imageQualitySeek.progress = settings.imageQuality.coerceIn(0, 9)
        binding.rawEncodingCheck.isChecked = settings.useRawEncoding
        updateQualityControls()

        binding.connectorInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1,
                connectors.map(::connectorLabel)))
        selectedConnectorIndex = connectors.indexOf(settings.connector).coerceIn(connectors.indices)
        binding.connectorInput.setText(connectorLabel(connectors[selectedConnectorIndex]), false)
        binding.connectorInput.setOnItemClickListener { _, _, position, _ ->
            selectedConnectorIndex = position
            updateConnector()
        }

        binding.authInput.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1,
                authModes.map(::authLabel)))
        selectedAuthIndex = authModes.indexOf(settings.sshAuthMode).coerceIn(authModes.indices)
        binding.authInput.setText(authLabel(authModes[selectedAuthIndex]), false)
        binding.authInput.setOnItemClickListener { _, _, position, _ ->
            selectedAuthIndex = position
            updateVisibility()
        }

        binding.imageQualitySeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = updateQualityControls()
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.rawEncodingCheck.setOnCheckedChangeListener { _, _ -> updateQualityControls() }
        binding.discoverButton.setOnClickListener { discover() }
        binding.saveButton.setOnClickListener { save(connect = false) }
        binding.connectButton.setOnClickListener { save(connect = true) }
        binding.advancedHeader.setOnClickListener { setAdvancedExpanded(!advancedExpanded) }
        setAdvancedExpanded(false)
        updateVisibility()
    }

    private fun populate(settings: ProviderSettings, savedSecrets: ProviderSecrets) {
        populating = true
        selectedConnectorIndex = connectors.indexOf(settings.connector).coerceIn(connectors.indices)
        binding.connectorInput.setText(connectorLabel(connectors[selectedConnectorIndex]), false)
        selectedAuthIndex = authModes.indexOf(settings.sshAuthMode).coerceIn(authModes.indices)
        binding.authInput.setText(authLabel(authModes[selectedAuthIndex]), false)
        val values = mapOf(
                "label" to settings.label, "apiBaseUrl" to settings.apiBaseUrl,
                "machineId" to settings.machineId, "sshHost" to settings.sshHost,
                "sshPort" to settings.sshPort.toString(), "sshUsername" to settings.sshUsername,
                "hostKeyFingerprint" to settings.hostKeyFingerprint,
                "vncHost" to settings.vncHost, "vncPort" to settings.vncPort.toString(),
                "width" to settings.width.toString(), "height" to settings.height.toString())
        values.forEach { (key, value) -> inputs[key]?.setText(value) }
        applySecrets(savedSecrets)
        binding.imageQualitySeek.progress = settings.imageQuality.coerceIn(0, 9)
        binding.rawEncodingCheck.isChecked = settings.useRawEncoding
        updateQualityControls()
        populating = false
        lastConnector = ""
        updateVisibility()
    }

    private fun updateConnector() {
        if (populating) return
        val choice = selectedConnector()
        if (choice != lastConnector) {
            val default = repository.defaults(choice)
            val previous = lastConnector
            if (previous.isNotBlank()) {
                inputs["machineId"]?.setText("")
                // Credentials are provider-scoped and must never be forwarded to another connector's host.
                inputs["apiKey"]?.setText("")
                inputs["token"]?.setText("")
                inputs["sshPassword"]?.setText("")
                inputs["privateKey"]?.setText("")
                inputs["vncPassword"]?.setText("")
                inputs["hostKeyFingerprint"]?.setText("")
            }
            // Refresh connector-owned defaults even while editing an existing record.
            inputs["apiBaseUrl"]?.setText(default.apiBaseUrl)
            if (choice == ProviderRegistry.FREESTYLE) {
                inputs["sshHost"]?.setText(default.sshHost)
                if (text("sshUsername").isBlank() || previous != ProviderRegistry.FREESTYLE)
                    inputs["sshUsername"]?.setText(default.sshUsername)
            }
        }
        updateVisibility()
    }

    private fun updateVisibility() {
        val choice = selectedConnector()
        val manual = choice == ProviderRegistry.MANUAL
        val instabox = choice == ProviderRegistry.INSTABOX_COMPATIBLE
        if (manual && lastConnector != ProviderRegistry.MANUAL) setAdvancedExpanded(true)
        lastConnector = choice

        binding.apiCard.isVisible = !manual
        binding.protocolNote.setText(when (choice) {
            ProviderRegistry.FREESTYLE -> R.string.provider_protocol_freestyle
            ProviderRegistry.INSTABOX_COMPATIBLE -> R.string.provider_protocol_instabox
            ProviderRegistry.MANUAL -> R.string.provider_protocol_manual
            else -> R.string.provider_protocol_instabox
        })
        if (instabox) {
            binding.machineIdLayout.hint = getString(R.string.provider_machine_id_auto)
            binding.machineIdLayout.helperText = getString(R.string.provider_machine_auto_help)
            binding.discoverButton.setText(R.string.provider_discover_instabox)
        } else if (!manual) {
            binding.machineIdLayout.hint = getString(R.string.provider_machine_id_freestyle)
            binding.machineIdLayout.helperText = getString(R.string.provider_freestyle_slug_required)
            binding.discoverButton.setText(R.string.provider_discover_freestyle)
        }

        binding.sshSection.isVisible = !instabox
        binding.sshHostLayout.isVisible = !instabox
        binding.sshPortLayout.isVisible = !instabox
        binding.authLayout.isVisible = manual
        binding.sshUsernameLayout.isVisible = !instabox
        val mode = selectedAuth()
        binding.tokenLayout.isVisible = manual && mode == SshAuthMode.SSH_AUTH_TOKEN
        binding.sshPasswordLayout.isVisible = manual && mode == SshAuthMode.PASSWORD
        binding.privateKeyLayout.isVisible = manual && mode == SshAuthMode.PRIVATE_KEY
        val configurableDesktop = instabox || choice == ProviderRegistry.FREESTYLE
        binding.desktopSizeRow.isVisible = configurableDesktop
        binding.desktopSizeHelp.isVisible = configurableDesktop
        binding.desktopSizeHelp.setText(if (instabox) R.string.provider_desktop_auto
                else R.string.provider_desktop_resize_help)
    }

    private fun setAdvancedExpanded(expanded: Boolean) {
        advancedExpanded = expanded
        binding.advancedContent.isVisible = expanded
        binding.advancedChevron.rotation = if (expanded) 180f else 0f
        binding.advancedHeader.contentDescription = getString(
                if (expanded) R.string.provider_hide_advanced else R.string.provider_show_advanced)
    }

    private fun save(connect: Boolean) = perform {
        val initial = validatedSettings(requireMachineId = false)
        if (initial.connector != ProviderRegistry.MANUAL && initial.machineId.isBlank()) {
            if (initial.connector == ProviderRegistry.FREESTYLE) {
                setError(getString(R.string.provider_freestyle_slug_required))
                return@perform
            }
            setStatus(R.string.provider_discovering)
            val machines = repository.discover(initial, currentSecrets())
            if (machines.isEmpty()) {
                setError(getString(R.string.provider_no_machines))
                return@perform
            }
            val chosen = chooseMachine(machines) ?: return@perform
            inputs["machineId"]?.setText(chosen)
            setStatus(R.string.provider_machine_auto_selected)
        }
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
        val connector = selectedConnector()
        if (connector == ProviderRegistry.MANUAL) {
            setError(getString(R.string.provider_manual_no_discovery))
            return@perform
        }
        val settings = validatedSettings(requireMachineId = false)
        if (connector == ProviderRegistry.FREESTYLE && settings.machineId.isBlank()) {
            setError(getString(R.string.provider_freestyle_slug_required))
            return@perform
        }
        setStatus(R.string.provider_discovering)
        val machines = repository.discover(settings, currentSecrets())
        if (machines.isEmpty()) {
            setError(getString(R.string.provider_no_machines))
            return@perform
        }
        val chosen = chooseMachine(machines) ?: return@perform
        inputs["machineId"]?.setText(chosen)
        setStatus(R.string.provider_machine_selected)
    }

    private suspend fun chooseMachine(machines: List<ProviderMachine>): String? {
        if (machines.size == 1) return machines.single().id
        val decision = CompletableDeferred<String?>()
        val dialog = AlertDialog.Builder(this).setTitle(R.string.provider_select_machine)
                .setItems(machines.map { "${it.label} (${it.state})" }.toTypedArray()) { _, i ->
                    decision.complete(machines[i].id)
                }.setNegativeButton(android.R.string.cancel) { _, _ ->
                    decision.complete(null)
                }.setOnCancelListener {
                    decision.complete(null)
                }.show()
        return try {
            decision.await()
        } finally {
            dialog.dismiss()
        }
    }

    private fun validatedSettings(requireMachineId: Boolean = true): ProviderSettings {
        val result = ProviderSettings(id = id ?: "default", label = text("label"), connector = selectedConnector(),
                apiBaseUrl = text("apiBaseUrl"), machineId = text("machineId"), sshHost = text("sshHost"),
                sshPort = port("sshPort", R.string.provider_ssh_port_invalid), sshUsername = text("sshUsername"),
                sshAuthMode = selectedAuth(), hostKeyFingerprint = text("hostKeyFingerprint"),
                vncHost = text("vncHost"), vncPort = port("vncPort", R.string.provider_vnc_port_invalid),
                width = dimension("width", 800..2560), height = dimension("height", 600..1600),
                imageQuality = binding.imageQualitySeek.progress,
                useRawEncoding = binding.rawEncodingCheck.isChecked)
        if (requireMachineId && result.connector != ProviderRegistry.MANUAL)
            require(result.machineId.isNotBlank()) { getString(R.string.provider_machine_required) }
        require(result.connector == ProviderRegistry.INSTABOX_COMPATIBLE || result.sshHost.isNotBlank()) {
            getString(R.string.provider_ssh_host_required)
        }
        require(result.vncHost.isNotBlank()) { getString(R.string.provider_vnc_host_required) }
        return result
    }

    private fun currentSecrets() = ProviderSecrets(apiKey = secret("apiKey"), token = secret("token"),
            sshPassword = secret("sshPassword"), privateKey = secret("privateKey"), vncPassword = secret("vncPassword"))

    private fun selectedConnector() = connectors[selectedConnectorIndex.coerceIn(connectors.indices)]
    private fun selectedAuth() = authModes[selectedAuthIndex.coerceIn(authModes.indices)]
    private fun authLabel(mode: SshAuthMode) = getString(when (mode) {
        SshAuthMode.SSH_AUTH_TOKEN -> R.string.provider_auth_token
        SshAuthMode.PASSWORD -> R.string.provider_auth_password
        SshAuthMode.PRIVATE_KEY -> R.string.provider_auth_key
    })
    private fun port(key: String, message: Int) = matchNumber(key).also { require(it in 1..65535) { getString(message) } }
    private fun dimension(key: String, range: IntRange) = matchNumber(key).also {
        require(it in range) { getString(R.string.provider_desktop_size_invalid) }
    }
    private fun matchNumber(key: String) = text(key).toIntOrNull()
            ?: throw IllegalArgumentException(getString(R.string.provider_invalid_number))

    private fun updateQualityControls() {
        binding.imageQualityValue.text = binding.imageQualitySeek.progress.toString()
        binding.imageQualitySeek.isEnabled = !binding.rawEncodingCheck.isChecked && !busy && !loading
    }

    private fun text(key: String) = inputs[key]?.text?.toString().orEmpty().trim()
    private fun secret(key: String) = inputs[key]?.text?.toString().orEmpty().ifBlank { null }

    private fun perform(action: suspend () -> Unit) = lifecycleScope.launch {
        if (busy || loading) return@launch
        busy = true
        setControlsEnabled(false)
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: ProviderHttpException) {
            setError(getString(R.string.provider_error, error.status))
        } catch (error: Exception) {
            setError(providerErrorMessage(error))
        } finally {
            busy = false
            setControlsEnabled(true)
        }
    }

    private fun setControlsEnabled(enabled: Boolean) {
        binding.saveButton.isEnabled = enabled
        binding.connectButton.isEnabled = enabled
        binding.discoverButton.isEnabled = enabled
        binding.connectorInput.isEnabled = enabled
        binding.authInput.isEnabled = enabled
        binding.rawEncodingCheck.isEnabled = enabled
        binding.advancedHeader.isEnabled = enabled
        inputs.values.forEach { it.isEnabled = enabled }
        updateQualityControls()
    }

    private fun setStatus(message: Int) {
        binding.statusText.setText(message)
        binding.statusText.setTextColor(MaterialColors.getColor(binding.statusText,
                com.google.android.material.R.attr.colorOnSurface))
        binding.statusText.isVisible = true
    }

    private fun setError(message: String) {
        binding.statusText.text = message
        binding.statusText.setTextColor(MaterialColors.getColor(binding.statusText,
                com.google.android.material.R.attr.colorError))
        binding.statusText.isVisible = true
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_CONNECTOR = "connector"
        const val EXTRA_SSH_HOST = "ssh_host"
        private const val KEY_CONNECTOR = "editor_connector"
        private const val KEY_AUTH = "editor_auth"
        private const val KEY_ADVANCED = "editor_advanced"
        private const val KEY_LOADED = "editor_loaded"
        private val SECRET_KEYS = listOf("apiKey", "token", "sshPassword", "privateKey", "vncPassword")
        fun intent(activity: AppCompatActivity, id: String? = null, connector: String? = null,
                   sshHost: String? = null) = android.content.Intent(activity, ProviderEditorActivity::class.java)
                .putExtra(EXTRA_ID, id).putExtra(EXTRA_CONNECTOR, connector)
                .putExtra(EXTRA_SSH_HOST, sshHost)
    }
}

class ProviderEditorViewModel : ViewModel() {
    val secrets = mutableMapOf<String, String>()
    var draftCaptured = false
}

private val providerStorageSupported get() = Build.VERSION.SDK_INT >= 23

private fun AppCompatActivity.showUnsupportedStorage() {
    AlertDialog.Builder(this).setTitle(R.string.provider_connections_title)
            .setMessage(R.string.provider_old_android).setCancelable(false)
            .setPositiveButton(android.R.string.ok) { _, _ -> finish() }.show()
}

private fun View.applySystemBarInsets() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
        insets
    }
    ViewCompat.requestApplyInsets(this)
}

fun connectorLabel(connector: String) = when (connector) {
    ProviderRegistry.FREESTYLE -> "Freestyle API"
    ProviderRegistry.MANUAL -> "Manual SSH-VNC"
    else -> "Instabox-compatible API"
}

private fun connectorShortLabel(connector: String) = when (connector) {
    ProviderRegistry.FREESTYLE -> "Freestyle"
    ProviderRegistry.MANUAL -> "Manual SSH-VNC"
    else -> "Instabox"
}
