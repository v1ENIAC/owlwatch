package tr.net.projecttienediagadv.owlwatch.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import tr.net.projecttienediagadv.owlwatch.R

/**
 * İzleyici ve Yayıncı Bluetooth ekranları için ortak modal diyaloglar:
 * 1. `showPairedDevicesDialog`: Eşleşmiş Bluetooth cihazlarını listeler (yenile + tıkla seç).
 * 2. `showDiscoverAndPairDialog`: Gerçek `BluetoothAdapter.startDiscovery()` + `ACTION_FOUND`
 *    ile yakındaki cihazları tarar, tıklayınca `createBond()` başlatır ve Sistem Bluetooth
 *    Ayarları kısayolu sunar.
 */
object BluetoothDevicePickerDialog {

    fun hasConnectPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasScanPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun showPairedDevicesDialog(
        context: Context,
        allowAllOption: Boolean = false,
        onDeviceSelected: (deviceName: String?, deviceAddress: String?) -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (6 * dp).toInt())
        }
        val scroll = ScrollView(context).apply { addView(listContainer) }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.bt_dialog_paired_title)
            .setView(scroll)
            .setNeutralButton(R.string.action_refresh, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        fun populate() {
            listContainer.removeAllViews()
            if (allowAllOption) {
                val allRow = createDeviceRow(
                    context = context,
                    title = context.getString(R.string.bt_target_all_paired),
                    subtitle = context.getString(R.string.bt_target_all_paired_desc)
                ) {
                    onDeviceSelected(null, null)
                    dialog.dismiss()
                }
                listContainer.addView(allRow)
            }

            if (!hasConnectPermission(context)) {
                listContainer.addView(createEmptyText(context, context.getString(R.string.bt_permission_needed)))
                return
            }

            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val bonded = runCatching { btManager?.adapter?.bondedDevices.orEmpty() }
                .getOrDefault(emptySet())

            if (bonded.isEmpty()) {
                listContainer.addView(createEmptyText(context, context.getString(R.string.bt_dialog_paired_empty)))
                return
            }

            bonded.sortedBy { runCatching { it.name }.getOrNull() ?: it.address }.forEach { device ->
                val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: device.address
                val address = device.address
                listContainer.addView(
                    createDeviceRow(context, name, address) {
                        onDeviceSelected(name, address)
                        dialog.dismiss()
                    }
                )
            }
        }

        dialog.setOnShowListener {
            populate()
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                populate()
            }
        }
        dialog.show()
    }

    @SuppressLint("MissingPermission")
    fun showDiscoverAndPairDialog(
        context: Context,
        onPairingInitiated: (deviceName: String, deviceAddress: String) -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (6 * dp).toInt())
        }
        val statusText = TextView(context).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.owl_text_secondary))
            setText(R.string.bt_dialog_discover_scanning)
            setPadding(0, 0, 0, (10 * dp).toInt())
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(context).apply { addView(listContainer) }
        root.addView(statusText)
        root.addView(scroll)

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        val foundAddresses = LinkedHashSet<String>()
        var receiverRegistered = false

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.bt_dialog_discover_title)
            .setView(root)
            .setPositiveButton(R.string.bt_open_system_settings) { _, _ ->
                runCatching { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                        if (device == null) return
                        val address = device.address ?: return
                        if (!foundAddresses.add(address)) return
                        val name = if (hasConnectPermission(context)) {
                            runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: address
                        } else {
                            address
                        }

                        listContainer.addView(
                            createDeviceRow(context, name, address) {
                                runCatching {
                                    if (hasScanPermission(context)) adapter?.cancelDiscovery()
                                    if (hasConnectPermission(context)) {
                                        device.createBond()
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.bt_pairing_requested, name),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        onPairingInitiated(name, address)
                                    } else {
                                        Toast.makeText(context, R.string.bt_permission_needed, Toast.LENGTH_SHORT).show()
                                    }
                                }
                                dialog.dismiss()
                            }
                        )
                    }

                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        if (foundAddresses.isEmpty()) {
                            statusText.setText(R.string.bt_dialog_discover_empty)
                        } else {
                            statusText.setText(R.string.bt_dialog_discover_done)
                        }
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            if (receiverRegistered) {
                runCatching { context.unregisterReceiver(receiver) }
                receiverRegistered = false
            }
            if (hasScanPermission(context)) {
                runCatching { adapter?.cancelDiscovery() }
            }
        }

        dialog.setOnShowListener {
            if (adapter == null || !adapter.isEnabled) {
                statusText.setText(R.string.bt_adapter_disabled)
                return@setOnShowListener
            }
            if (!hasScanPermission(context)) {
                statusText.setText(R.string.bt_permission_needed)
                return@setOnShowListener
            }
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                receiverRegistered = true
                if (adapter.isDiscovering) adapter.cancelDiscovery()
                val started = adapter.startDiscovery()
                if (!started) {
                    statusText.setText(R.string.bt_dialog_discover_failed)
                }
            }.onFailure {
                statusText.setText(R.string.bt_dialog_discover_failed)
            }
        }

        dialog.show()
    }

    private fun createDeviceRow(
        context: Context,
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): View {
        val dp = context.resources.displayMetrics.density
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_input_dark)
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * dp).toInt()
            }
            setOnClickListener { onClick() }
        }
        row.addView(
            TextView(context).apply {
                text = title
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.owl_text_primary))
            }
        )
        row.addView(
            TextView(context).apply {
                text = subtitle
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.owl_text_secondary))
            }
        )
        return row
    }

    private fun createEmptyText(context: Context, message: String): TextView {
        val dp = context.resources.displayMetrics.density
        return TextView(context).apply {
            text = message
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.owl_text_secondary))
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
        }
    }
}
