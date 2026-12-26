package dev.dheeraj.pocket

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger

/** Recreate both registries and queue the result before any launcher has registered. */
internal class FreshPicker(private val destination: Uri?) {
    private val registryState = Bundle()
    private val code = AtomicInteger(-1)
    private val instances = AtomicInteger()
    val launched get() = code.get() != -1
    val restored get() = instances.get() > 1

    @Composable fun Host(content: @Composable () -> Unit) {
        val owner = remember {
            object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory, ActivityResultRegistryOwner {
                override val viewModelStore = ViewModelStore()
                override val defaultViewModelProviderFactory = ViewModelProvider.AndroidViewModelFactory(
                    InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
                )
                override val activityResultRegistry = object : ActivityResultRegistry() {
                    override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                        input: I, options: ActivityOptionsCompat?) {
                        code.set(requestCode)
                        onSaveInstanceState(registryState)
                    }
                }
                init {
                    if (instances.incrementAndGet() > 1) {
                        activityResultRegistry.onRestoreInstanceState(registryState)
                        val status = if (destination == null) Activity.RESULT_CANCELED else Activity.RESULT_OK
                        check(activityResultRegistry.dispatchResult(code.get(), status, Intent().setData(destination)))
                    }
                }
            }
        }
        DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
        CompositionLocalProvider(
            LocalViewModelStoreOwner provides owner, LocalActivityResultRegistryOwner provides owner, content = content
        )
    }
}
