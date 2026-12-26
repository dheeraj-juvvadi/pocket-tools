package dev.dheeraj.pocket.scan

import android.Manifest
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.dheeraj.pocket.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CameraPermissionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var requests = 0

    /** No system prompt, no camera access and no changes to the device's permission settings. */
    private fun denyCamera(content: @Composable () -> Unit) {
        val context = object : ContextWrapper(compose.activity) {
            override fun checkSelfPermission(permission: String) =
                if (permission == Manifest.permission.CAMERA) PackageManager.PERMISSION_DENIED
                else super.checkSelfPermission(permission)
        }
        val registry = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                    input: I, options: ActivityOptionsCompat?) {
                    check(contract is ActivityResultContracts.RequestPermission)
                    assertEquals(Manifest.permission.CAMERA, input)
                    requests++
                    dispatchResult(requestCode, false)
                }
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context, LocalActivityResultRegistryOwner provides registry) {
                PocketTheme(dark = false) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding()) { content() }
                }
            }
        }
    }

    @Test fun captureAsksOnlyOnDemandAndLeavesImportsReachableOnDenial() {
        denyCamera { ScannerScreen(onBack = {}, onSaved = { _, _ -> }) }
        compose.onNodeWithText("Camera").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }
        compose.onNodeWithText("Camera").performClick()
        compose.onNodeWithText("Camera access is off").assertIsDisplayed()
        compose.onNodeWithText("Open settings").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Photos").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Files").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Use system camera").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Camera").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test fun pairingOffersImageAndPasteWithoutCameraAccess() {
        var images = 0
        var pasted = 0
        denyCamera {
            PairingScanner(onBack = {}, onCode = { error("No camera permission") },
                onImage = { images++ }, onPaste = { pasted++ })
        }
        compose.onNodeWithText("Image").performScrollTo().performClick()
        compose.onNodeWithText("Paste").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, requests)
            assertEquals(1, images)
            assertEquals(1, pasted)
        }
    }

    @Test fun autoScanRequestsCameraDirectlyWithoutLaunchingAnotherScanner() {
        denyCamera { ScannerScreen(onBack = {}, onSaved = { _, _ -> }) }
        compose.onNodeWithText("Auto scan").performClick()
        compose.onNodeWithText("Camera access is off").assertIsDisplayed()
        compose.onNodeWithText("Auto scan unavailable").assertDoesNotExist()
        compose.onNodeWithText("Photos").performScrollTo().assertIsEnabled()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test fun cameraFailureOffersAnotherAttemptAndTheSystemCamera() {
        var retry = 0
        var external = 0
        compose.setContent {
            PocketTheme(dark = true) {
                CameraRecovery(CameraActions("Page 1", {}, {}, {}, { external++ }),
                    allowed = true, canAsk = false, failure = "Another app is using the camera.",
                    settingsMissing = false, retry = { retry++ }, settings = {})
            }
        }
        compose.onNodeWithText("Try again").performScrollTo().performClick()
        compose.onNodeWithText("Use system camera").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, retry)
            assertEquals(1, external)
        }
    }

    /** Only on an explicitly selected virtual camera, with access already granted by the runner. */
    @Test fun emulatorCaptureEntersReviewWithAnEditablePage() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("scanCamera") == "true")
        assumeTrue(Build.HARDWARE in listOf("ranchu", "goldfish") || Build.MODEL.contains("sdk_gphone"))
        assertEquals(PackageManager.PERMISSION_GRANTED, compose.activity.checkSelfPermission(Manifest.permission.CAMERA))
        lateinit var scanner: ScannerModel
        compose.setContent {
            PocketTheme(dark = true) {
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    val model = viewModel<ScannerModel>()
                    SideEffect { scanner = model }
                    ScannerScreen(onBack = {}, onSaved = { _, _ -> })
                }
            }
        }
        compose.onNodeWithText("Auto scan").performClick()
        compose.waitUntil(12_000) {
            compose.onAllNodes(hasContentDescription("Capture page") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Capture page").performClick()
        compose.waitUntil(15_000) { scanner.work == null && scanner.book.pages.size == 1 }
        compose.onNodeWithText("Page 1 of 1").assertIsDisplayed()
        compose.onNodeWithText("Crop").performClick()
        compose.onNodeWithText("Reset").assertIsEnabled()
        compose.runOnIdle { assertTrue(scanner.book.current!!.crop.isValid()) }
    }
}
