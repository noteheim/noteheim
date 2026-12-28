package com.noteheim.app

import android.content.Context
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * The server sends a note here as soon as its reminder has changed on another device, and the phone sets its alarm. It's
 * the same Web Push as for browsers, delivered by Google Play services, which can't read it.
 */
class Push : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        Repo.subscribe(endpoint)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        if (message.decrypted) Repo.pushed(message.content.decodeToString())
    }

    // Then SyncWorker looks more often.
    override fun onRegistrationFailed(reason: FailedReason, instance: String) {}
    override fun onUnregistered(instance: String) {}

    companion object {
        fun available(context: Context) = runCatching { context.packageManager.getPackageInfo("com.google.android.gms", 0) }.isSuccess

        /** The answer is [onNewEndpoint]. [key] is the server's, nobody else can send anything here. */
        fun register(context: Context, key: String) {
            UnifiedPush.saveDistributor(context, context.packageName)
            UnifiedPush.register(context, vapid = key)
        }

        fun unregister(context: Context) = UnifiedPush.unregister(context)
    }
}
