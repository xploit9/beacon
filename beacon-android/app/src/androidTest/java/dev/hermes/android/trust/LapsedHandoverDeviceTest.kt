package dev.hermes.android.trust

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.core.Scope
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LapsedHandoverDeviceTest {
    @Test fun completingAnotherAccountsSignInClearsTheDisplayedChatAndBar() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as BeaconApplication
        instrumentation.runOnMainSync {
            val store = ViewModelStore()
            try {
                val vm = ViewModelProvider(store, viewModelFactory {
                    initializer { BeaconViewModel(app, SavedStateHandle()) }
                })[BeaconViewModel::class.java]
                val first = Scope("https://hermes.example", "fixture-owner", "default", "")
                val previousChat = ChatState(sessionId = "fixture-old-chat", title = "Previous account chat")

                fun showLapsedChat() {
                    field("lapsedAccount").set(vm, first)
                    flow<ChatState>(vm, "_chat").value = previousChat
                    flow<AppState>(vm, "_ui").value = AppState(signInLapsed = true)
                }

                showLapsedChat()
                vm.finishLapsedSignIn(first.session("fixture-new-session"))
                assertEquals(previousChat, vm.chat.value)
                assertFalse(vm.ui.value.signInLapsed)

                showLapsedChat()
                vm.finishLapsedSignIn(first.copy(owner = "fixture-next-owner"))
                assertEquals("", vm.chat.value.sessionId)
                assertFalse(vm.ui.value.signInLapsed)
            } finally {
                store.clear()
            }
        }
    }

    private fun field(name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = field(name).get(vm) as MutableStateFlow<T>
}
