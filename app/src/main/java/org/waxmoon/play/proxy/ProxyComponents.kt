package org.waxmoon.play.proxy

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.telecom.ConnectionService
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ProgressBar
import com.ark.vdroid.waxmoon.engine.DexWaxmoonEngine
import com.ark.vdroid.waxmoon.engine.VirtualEngine
import com.ark.vdroid.waxmoon.engine.PersistentLog

open class ProxyActivity : Activity() {
    class B : ProxyActivity()
    class BT : ProxyActivity()
    class L : ProxyActivity()
    class LT : ProxyActivity()
    class P : ProxyActivity()
    class PT : ProxyActivity()
    class WL : ProxyActivity()
    class WP : ProxyActivity()
    class I : ProxyActivity()
}

class ProxyAddAccountSettings : Activity()
class ProxyChooseAccountTypeActivity : Activity()
class ProxyChooseTypeAndAccountActivity : Activity()
class ProxyCredentialActivity : Activity() {
    private var pendingReceiver: android.os.ResultReceiver? = null
    private var pendingToken: android.os.IBinder? = null
    private var pendingProviderId: String? = null
    private var pendingEntryKey: String? = null
    private var pendingEntrySubkey: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null && savedInstanceState.containsKey(KEY_RECEIVER)) {
            @Suppress("DEPRECATION")
            pendingReceiver = if (android.os.Build.VERSION.SDK_INT >= 33) {
                savedInstanceState.getParcelable(KEY_RECEIVER, android.os.ResultReceiver::class.java)
            } else {
                savedInstanceState.getParcelable(KEY_RECEIVER)
            }
            pendingToken = savedInstanceState.getBinder(KEY_TOKEN)
            pendingProviderId = savedInstanceState.getString(KEY_PROVIDER_ID)
            pendingEntryKey = savedInstanceState.getString(KEY_ENTRY_KEY)
            pendingEntrySubkey = savedInstanceState.getString(KEY_ENTRY_SUBKEY)
            return
        }
        handleCredentialIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingReceiver?.let { outState.putParcelable(KEY_RECEIVER, it) }
        outState.putBinder(KEY_TOKEN, pendingToken)
        outState.putString(KEY_PROVIDER_ID, pendingProviderId)
        outState.putString(KEY_ENTRY_KEY, pendingEntryKey)
        outState.putString(KEY_ENTRY_SUBKEY, pendingEntrySubkey)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCredentialIntent(intent)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CODE_ENTRY) return
        val receiver = pendingReceiver
        val token = pendingToken
        val providerId = pendingProviderId
        val entryKey = pendingEntryKey
        val entrySubkey = pendingEntrySubkey
        PersistentLog.i("ProxyCredential", "entry resultCode=$resultCode hasData=${data != null} provider=$providerId")

        if (receiver != null && token != null && providerId != null && entryKey != null && entrySubkey != null) {
            val sent = runCatching {
                val ppiCls = findCredClass("ProviderPendingIntentResponse")
                val ppiCtor = ppiCls.getDeclaredConstructor(Integer.TYPE, Intent::class.java).apply {
                    isAccessible = true
                }
                val ppi = ppiCtor.newInstance(resultCode, data)

                val selCls = findCredClass("UserSelectionDialogResult")
                val selCtor = selCls.getDeclaredConstructor(
                    android.os.IBinder::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    ppiCls
                ).apply { isAccessible = true }
                val sel = selCtor.newInstance(token, providerId, entryKey, entrySubkey, ppi)

                val bundle = Bundle()
                invokeAddToBundle(selCls, sel, bundle)
                receiver.send(2, bundle)
                true
            }.onFailure {
                PersistentLog.w("ProxyCredential", "UserSelectionDialogResult failed: ${it.message}", it)
            }.getOrDefault(false)
            if (!sent) {
                sendBaseResult(receiver, token, 3)
            }
        } else {
            sendBaseResult(receiver, token, 3)
        }
        finish()
    }

    private fun handleCredentialIntent(intent: Intent?) {
        val extras = intent?.extras
        val keys = extras?.keySet()?.joinToString(", ") ?: "none"
        @Suppress("DEPRECATION")
        val enabledList = extras?.get("android.credentials.selection.extra.ENABLED_PROVIDER_DATA_LIST") as? List<*>
        @Suppress("DEPRECATION")
        val disabledList = extras?.get("android.credentials.selection.extra.DISABLED_PROVIDER_DATA_LIST") as? List<*>

        val receiver = if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(
                "android.credentials.selection.extra.RESULT_RECEIVER",
                android.os.ResultReceiver::class.java
            )
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("android.credentials.selection.extra.RESULT_RECEIVER")
        }

        @Suppress("DEPRECATION")
        val requestInfo = extras?.get("android.credentials.selection.extra.REQUEST_INFO")
        val token = requestInfo?.let {
            runCatching { it.javaClass.getMethod("getToken").invoke(it) as? android.os.IBinder }.getOrNull()
        }

        val entryMatch = findFirstLaunchableEntry(enabledList)
        PersistentLog.i(
            "ProxyCredential",
            "action=${intent?.action} enabled=${enabledList?.size ?: 0} disabled=${disabledList?.size ?: 0} match=${entryMatch?.providerId}/${entryMatch?.key} extras=[$keys]"
        )

        if (entryMatch != null && receiver != null && token != null) {
            val targetBinder = runCatching {
                val f = android.app.PendingIntent::class.java.getDeclaredField("mTarget").apply {
                    isAccessible = true
                }
                val iface = f.get(entryMatch.pendingIntent) as? android.os.IInterface
                iface?.asBinder()
            }.getOrElse {
                runCatching {
                    val sender = entryMatch.pendingIntent.intentSender
                    val f = android.content.IntentSender::class.java.getDeclaredField("mTarget").apply {
                        isAccessible = true
                    }
                    val iface = f.get(sender) as? android.os.IInterface
                    iface?.asBinder()
                }.getOrNull()
            }
            val desc = runCatching { targetBinder?.interfaceDescriptor }.getOrNull()
            PersistentLog.i(
                "ProxyCredential",
                "pi creator=${entryMatch.pendingIntent.creatorPackage} target=${targetBinder?.javaClass?.name} desc=$desc"
            )

            // If targetBinder is Waxmoon's IHIntentSender, transact(3) = w(resultTo) returns a real system PendingIntent
            // routed through ProxyActivity$P* into the virtual space.
            val launchPi = if (targetBinder != null && desc != null && desc.contains("IHIntentSender")) {
                val activityToken = runCatching {
                    Activity::class.java.getDeclaredField("mToken").apply { isAccessible = true }.get(this) as? android.os.IBinder
                }.getOrNull()
                runCatching {
                    val data = android.os.Parcel.obtain()
                    val reply = android.os.Parcel.obtain()
                    try {
                        data.writeInterfaceToken(desc)
                        data.writeStrongBinder(activityToken)
                        if (targetBinder.transact(3, data, reply, 0)) {
                            reply.readException()
                            if (reply.readInt() != 0) android.app.PendingIntent.CREATOR.createFromParcel(reply) else null
                        } else {
                            null
                        }
                    } finally {
                        reply.recycle()
                        data.recycle()
                    }
                }.onFailure {
                    PersistentLog.w("ProxyCredential", "IHIntentSender.w failed: ${it.message}", it)
                }.getOrNull() ?: entryMatch.pendingIntent
            } else {
                entryMatch.pendingIntent
            }
            PersistentLog.i("ProxyCredential", "launchPi creator=${launchPi.creatorPackage}")

            pendingReceiver = receiver
            pendingToken = token
            pendingProviderId = entryMatch.providerId
            pendingEntryKey = entryMatch.key
            pendingEntrySubkey = entryMatch.subkey

            val launched = runCatching {
                startIntentSenderForResult(
                    launchPi.intentSender,
                    REQUEST_CODE_ENTRY,
                    entryMatch.fillInIntent,
                    0,
                    0,
                    0
                )
                true
            }.onFailure {
                PersistentLog.w("ProxyCredential", "startIntentSenderForResult failed: ${it.message}", it)
            }.getOrDefault(false)
            if (launched) return
        }

        sendBaseResult(receiver, token, 3)
        setResult(RESULT_CANCELED)
        finish()
    }

    private data class LaunchableEntry(
        val providerId: String,
        val key: String,
        val subkey: String,
        val pendingIntent: android.app.PendingIntent,
        val fillInIntent: Intent?
    )

    private fun findFirstLaunchableEntry(enabledList: List<*>?): LaunchableEntry? {
        if (enabledList.isNullOrEmpty()) return null
        for (provider in enabledList) {
            if (provider == null) continue
            val pCls = provider.javaClass
            val providerId = runCatching {
                pCls.getMethod("getProviderFlattenedComponentName").invoke(provider) as? String
            }.getOrNull() ?: continue

            val entries = buildList {
                (runCatching { pCls.getMethod("getCredentialEntries").invoke(provider) as? List<*> }.getOrNull())
                    ?.let(::addAll)
                (runCatching { pCls.getMethod("getAuthenticationEntries").invoke(provider) as? List<*> }.getOrNull())
                    ?.let(::addAll)
            }
            for (entry in entries) {
                if (entry == null) continue
                val eCls = entry.javaClass
                val key = runCatching { eCls.getMethod("getKey").invoke(entry) as? String }.getOrNull() ?: continue
                val subkey = runCatching { eCls.getMethod("getSubkey").invoke(entry) as? String }.getOrNull().orEmpty()
                val slice = runCatching {
                    eCls.getMethod("getSlice").invoke(entry) as? android.app.slice.Slice
                }.getOrNull() ?: continue
                val pi = extractPendingIntent(slice) ?: continue
                val fillInIntent = runCatching {
                    eCls.getMethod("getFrameworkExtrasIntent").invoke(entry) as? Intent
                }.getOrNull()
                return LaunchableEntry(providerId, key, subkey, pi, fillInIntent)
            }
        }
        return null
    }

    private fun extractPendingIntent(slice: android.app.slice.Slice): android.app.PendingIntent? {
        for (item in slice.items) {
            if (item.format == android.app.slice.SliceItem.FORMAT_ACTION) {
                item.action?.let { return it }
            }
            if (item.format == android.app.slice.SliceItem.FORMAT_SLICE) {
                item.slice?.let { nested ->
                    extractPendingIntent(nested)?.let { return it }
                }
            }
        }
        return null
    }

    private fun sendBaseResult(receiver: android.os.ResultReceiver?, token: android.os.IBinder?, code: Int) {
        if (receiver == null) return
        val bundle = Bundle()
        if (token != null) {
            runCatching {
                val baseResultCls = findCredClass("BaseDialogResult")
                val ctor = baseResultCls.getDeclaredConstructor(android.os.IBinder::class.java).apply {
                    isAccessible = true
                }
                val baseResult = ctor.newInstance(token)
                invokeAddToBundle(baseResultCls, baseResult, bundle)
            }.onFailure {
                PersistentLog.w("ProxyCredential", "BaseDialogResult build failed: ${it.message}", it)
            }
        }
        receiver.send(code, bundle)
    }

    private fun findCredClass(simpleName: String): Class<*> {
        return runCatching { Class.forName("android.credentials.selection.$simpleName") }
            .getOrElse { Class.forName("android.credentials.ui.$simpleName") }
    }

    private fun invokeAddToBundle(cls: Class<*>, instance: Any, bundle: Bundle) {
        val staticMethod = runCatching {
            cls.getDeclaredMethod("addToBundle", cls, Bundle::class.java).apply { isAccessible = true }
        }.getOrNull()
        if (staticMethod != null) {
            staticMethod.invoke(null, instance, bundle)
        } else {
            cls.getDeclaredMethod("addToBundle", Bundle::class.java)
                .apply { isAccessible = true }
                .invoke(instance, bundle)
        }
    }

    companion object {
        private const val REQUEST_CODE_ENTRY = 4101
        private const val KEY_RECEIVER = "pending_receiver"
        private const val KEY_TOKEN = "pending_token"
        private const val KEY_PROVIDER_ID = "pending_provider_id"
        private const val KEY_ENTRY_KEY = "pending_entry_key"
        private const val KEY_ENTRY_SUBKEY = "pending_entry_subkey"
    }
}

class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        val pb = ProgressBar(this).apply { isIndeterminate = true }
        root.addView(
            pb,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        setContentView(root)
        val engine: VirtualEngine = DexWaxmoonEngine
        engine.onAssistCreate(this)
    }

    open class BaseSlot : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            if (intent?.getBooleanExtra("reserveProc", false) == true) {
                setResult(RESULT_OK)
                finish()
            } else {
                val engine: VirtualEngine = DexWaxmoonEngine
                engine.onAssistSlotCreate(this)
            }
        }
    }

    class P0 : BaseSlot()
    class P1 : BaseSlot()
    class P2 : BaseSlot()
    class P3 : BaseSlot()
    class P4 : BaseSlot()
    class P5 : BaseSlot()
    class P6 : BaseSlot()
    class P7 : BaseSlot()
    class P8 : BaseSlot()
    class P9 : BaseSlot()
    class P10 : BaseSlot()
    class P11 : BaseSlot()
    class P12 : BaseSlot()
    class P13 : BaseSlot()
    class P14 : BaseSlot()
    class P15 : BaseSlot()
    class P16 : BaseSlot()
    class P17 : BaseSlot()
    class P18 : BaseSlot()
    class P19 : BaseSlot()
    class P20 : BaseSlot()
    class P21 : BaseSlot()
    class P22 : BaseSlot()
    class P23 : BaseSlot()
    class P24 : BaseSlot()
    class P25 : BaseSlot()
    class P26 : BaseSlot()
    class P27 : BaseSlot()
    class P28 : BaseSlot()
    class P29 : BaseSlot()
    class P30 : BaseSlot()
    class P31 : BaseSlot()
    class P32 : BaseSlot()
    class P33 : BaseSlot()
    class P34 : BaseSlot()
    class P35 : BaseSlot()
    class P36 : BaseSlot()
    class P37 : BaseSlot()
    class P38 : BaseSlot()
    class P39 : BaseSlot()
    class P40 : BaseSlot()
    class P41 : BaseSlot()
    class P42 : BaseSlot()
    class P43 : BaseSlot()
    class P44 : BaseSlot()
    class P45 : BaseSlot()
    class P46 : BaseSlot()
    class P47 : BaseSlot()
    class P48 : BaseSlot()
    class P49 : BaseSlot()
}

open class ProxyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {}
    class I : ProxyReceiver()
}

class ProxyNotificationService : NotificationListenerService()
class ProxyTelecomService : ConnectionService()
