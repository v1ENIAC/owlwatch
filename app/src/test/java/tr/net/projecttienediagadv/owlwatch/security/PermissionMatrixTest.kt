package tr.net.projecttienediagadv.owlwatch.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionMatrixTest {

    private val apiLevels = listOf(28, 30, 31, 32, 33, 34, 35)

    // --- API 28 (Android 9) exhaustive DeviceRole x TransportMode matrix ---

    @Test
    fun api28_viewerOnly_allTransports_requiresNoRuntimePermissions() {
        for (mode in TransportMode.values()) {
            val perms = PermissionMatrix.requiredRuntimePermissions(
                role = DeviceRole.VIEWER_ONLY,
                transportMode = mode,
                sdkInt = 28,
            )
            assertEquals("API 28 VIEWER_ONLY ($mode)", emptyList<String>(), perms)
        }
    }

    @Test
    fun api28_broadcasterAndBoth_allTransports_requireCameraAndAudioOnly() {
        val expected = listOf(
            PermissionMatrix.PERMISSION_CAMERA,
            PermissionMatrix.PERMISSION_RECORD_AUDIO,
        )
        for (role in listOf(DeviceRole.BROADCASTER_ONLY, DeviceRole.BOTH)) {
            for (mode in TransportMode.values()) {
                val perms = PermissionMatrix.requiredRuntimePermissions(role, mode, sdkInt = 28)
                assertEquals("API 28 $role ($mode)", expected, perms)
            }
        }
    }

    // --- API 31 (Android 12) exhaustive DeviceRole x TransportMode matrix ---

    @Test
    fun api31_closedNetwork_and_remoteWan_neverRequestBluetoothOrNotifications() {
        for (mode in listOf(TransportMode.CLOSED_NETWORK, TransportMode.REMOTE_WAN)) {
            assertEquals(
                emptyList<String>(),
                PermissionMatrix.requiredRuntimePermissions(DeviceRole.VIEWER_ONLY, mode, sdkInt = 31),
            )
            val expectedMedia = listOf(
                PermissionMatrix.PERMISSION_CAMERA,
                PermissionMatrix.PERMISSION_RECORD_AUDIO,
            )
            assertEquals(
                expectedMedia,
                PermissionMatrix.requiredRuntimePermissions(DeviceRole.BROADCASTER_ONLY, mode, sdkInt = 31),
            )
            assertEquals(
                expectedMedia,
                PermissionMatrix.requiredRuntimePermissions(DeviceRole.BOTH, mode, sdkInt = 31),
            )
        }
    }

    @Test
    fun api31_bluetooth_requestsBluetoothConnectAndScan() {
        assertEquals(
            listOf(
                PermissionMatrix.PERMISSION_BLUETOOTH_CONNECT,
                PermissionMatrix.PERMISSION_BLUETOOTH_SCAN,
            ),
            PermissionMatrix.requiredRuntimePermissions(
                DeviceRole.VIEWER_ONLY,
                TransportMode.BLUETOOTH,
                sdkInt = 31,
            ),
        )

        val expectedWithMedia = listOf(
            PermissionMatrix.PERMISSION_CAMERA,
            PermissionMatrix.PERMISSION_RECORD_AUDIO,
            PermissionMatrix.PERMISSION_BLUETOOTH_CONNECT,
            PermissionMatrix.PERMISSION_BLUETOOTH_SCAN,
        )
        assertEquals(
            expectedWithMedia,
            PermissionMatrix.requiredRuntimePermissions(
                DeviceRole.BROADCASTER_ONLY,
                TransportMode.BLUETOOTH,
                sdkInt = 31,
            ),
        )
        assertEquals(
            expectedWithMedia,
            PermissionMatrix.requiredRuntimePermissions(
                DeviceRole.BOTH,
                TransportMode.BLUETOOTH,
                sdkInt = 31,
            ),
        )
    }

    // --- API 33+ (Android 13, 14, 15) exhaustive DeviceRole x TransportMode matrix ---

    @Test
    fun api33Plus_viewerOnly_allTransports() {
        for (sdk in listOf(33, 34, 35)) {
            assertEquals(
                listOf(
                    PermissionMatrix.PERMISSION_NEARBY_WIFI_DEVICES,
                    PermissionMatrix.PERMISSION_POST_NOTIFICATIONS,
                ),
                PermissionMatrix.requiredRuntimePermissions(
                    DeviceRole.VIEWER_ONLY,
                    TransportMode.CLOSED_NETWORK,
                    sdkInt = sdk,
                ),
            )
            assertEquals(
                listOf(PermissionMatrix.PERMISSION_POST_NOTIFICATIONS),
                PermissionMatrix.requiredRuntimePermissions(
                    DeviceRole.VIEWER_ONLY,
                    TransportMode.REMOTE_WAN,
                    sdkInt = sdk,
                ),
            )
            assertEquals(
                listOf(
                    PermissionMatrix.PERMISSION_BLUETOOTH_CONNECT,
                    PermissionMatrix.PERMISSION_BLUETOOTH_SCAN,
                    PermissionMatrix.PERMISSION_POST_NOTIFICATIONS,
                ),
                PermissionMatrix.requiredRuntimePermissions(
                    DeviceRole.VIEWER_ONLY,
                    TransportMode.BLUETOOTH,
                    sdkInt = sdk,
                ),
            )
        }
    }

    @Test
    fun api33Plus_broadcasterAndBoth_allTransports() {
        for (sdk in listOf(33, 34, 35)) {
            for (role in listOf(DeviceRole.BROADCASTER_ONLY, DeviceRole.BOTH)) {
                assertEquals(
                    listOf(
                        PermissionMatrix.PERMISSION_CAMERA,
                        PermissionMatrix.PERMISSION_RECORD_AUDIO,
                        PermissionMatrix.PERMISSION_NEARBY_WIFI_DEVICES,
                        PermissionMatrix.PERMISSION_POST_NOTIFICATIONS,
                    ),
                    PermissionMatrix.requiredRuntimePermissions(role, TransportMode.CLOSED_NETWORK, sdk),
                )
                assertEquals(
                    listOf(
                        PermissionMatrix.PERMISSION_CAMERA,
                        PermissionMatrix.PERMISSION_RECORD_AUDIO,
                        PermissionMatrix.PERMISSION_POST_NOTIFICATIONS,
                    ),
                    PermissionMatrix.requiredRuntimePermissions(role, TransportMode.REMOTE_WAN, sdk),
                )
                assertEquals(
                    listOf(
                        PermissionMatrix.PERMISSION_CAMERA,
                        PermissionMatrix.PERMISSION_RECORD_AUDIO,
                        PermissionMatrix.PERMISSION_BLUETOOTH_CONNECT,
                        PermissionMatrix.PERMISSION_BLUETOOTH_SCAN,
                        PermissionMatrix.PERMISSION_POST_NOTIFICATIONS,
                    ),
                    PermissionMatrix.requiredRuntimePermissions(role, TransportMode.BLUETOOTH, sdk),
                )
            }
        }
    }

    // --- Cross-cutting security invariants ---

    @Test
    fun securityInvariant_viewerOnlyNeverRequestsCameraOrMicrophone() {
        for (sdk in apiLevels) {
            for (mode in TransportMode.values()) {
                val perms = PermissionMatrix.requiredRuntimePermissions(DeviceRole.VIEWER_ONLY, mode, sdk)
                assertFalse("CAMERA leaked for VIEWER_ONLY/$mode/API$sdk", PermissionMatrix.PERMISSION_CAMERA in perms)
                assertFalse("RECORD_AUDIO leaked for VIEWER_ONLY/$mode/API$sdk", PermissionMatrix.PERMISSION_RECORD_AUDIO in perms)
            }
        }
    }

    @Test
    fun securityInvariant_nonBluetoothModesNeverRequestBluetoothPermissions() {
        for (sdk in apiLevels) {
            for (role in DeviceRole.values()) {
                for (mode in listOf(TransportMode.CLOSED_NETWORK, TransportMode.REMOTE_WAN)) {
                    val perms = PermissionMatrix.requiredRuntimePermissions(role, mode, sdk)
                    assertFalse(PermissionMatrix.PERMISSION_BLUETOOTH_SCAN in perms)
                    assertFalse(PermissionMatrix.PERMISSION_BLUETOOTH_CONNECT in perms)
                }
            }
        }
    }

    @Test
    fun securityInvariant_noLocationOrInstallTimePermissionsAndNoDuplicates() {
        val forbiddenRuntime = setOf(
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.INTERNET",
            "android.permission.WAKE_LOCK",
            "android.permission.BLUETOOTH",
            "android.permission.BLUETOOTH_ADMIN",
        )
        for (sdk in apiLevels) {
            for (role in DeviceRole.values()) {
                for (mode in TransportMode.values()) {
                    val perms = PermissionMatrix.requiredRuntimePermissions(role, mode, sdk)
                    assertEquals("Duplicate permissions for $role/$mode/API$sdk", perms.size, perms.toSet().size)
                    for (forbidden in forbiddenRuntime) {
                        assertFalse(
                            "Forbidden runtime permission $forbidden in $role/$mode/API$sdk",
                            forbidden in perms,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun missingRuntimePermissions_filtersAlreadyGrantedPermissions() {
        val missing = PermissionMatrix.missingRuntimePermissions(
            role = DeviceRole.BOTH,
            transportMode = TransportMode.BLUETOOTH,
            sdkInt = 33,
            grantedPermissions = setOf(
                PermissionMatrix.PERMISSION_CAMERA,
                PermissionMatrix.PERMISSION_BLUETOOTH_CONNECT,
            ),
        )
        assertEquals(
            listOf(
                PermissionMatrix.PERMISSION_RECORD_AUDIO,
                PermissionMatrix.PERMISSION_BLUETOOTH_SCAN,
                PermissionMatrix.PERMISSION_POST_NOTIFICATIONS,
            ),
            missing,
        )
    }

    @Test
    fun isPermissionRequired_matchesMatrix() {
        assertTrue(
            PermissionMatrix.isPermissionRequired(
                DeviceRole.BROADCASTER_ONLY,
                TransportMode.CLOSED_NETWORK,
                33,
                PermissionMatrix.PERMISSION_NEARBY_WIFI_DEVICES,
            ),
        )
        assertFalse(
            PermissionMatrix.isPermissionRequired(
                DeviceRole.VIEWER_ONLY,
                TransportMode.CLOSED_NETWORK,
                33,
                PermissionMatrix.PERMISSION_CAMERA,
            ),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun belowMinSdk_throwsIllegalArgumentException() {
        PermissionMatrix.requiredRuntimePermissions(
            role = DeviceRole.VIEWER_ONLY,
            transportMode = TransportMode.CLOSED_NETWORK,
            sdkInt = 27,
        )
    }
}
