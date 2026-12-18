package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryFailure
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/** Offers one "Sign in" notification while connections fail because the Boundary token is missing or expired. */
@Service(Service.Level.APP)
internal class SignInPrompt(private val scope: CoroutineScope) {
    private val lock = Any()
    private var shown: Notification? = null
    private val signingIn = AtomicBoolean(false)

    fun offer(project: Project?) {
        val app = ApplicationManager.getApplication() ?: return
        if (app.isDisposed || signingIn.get()) return
        val target = project?.takeUnless { it.isDefault || it.isDisposed }
        val notification = synchronized(lock) {
            if (shown?.isExpired == false) return
            val projectRef = target?.let { WeakReference(it) }
            group().createNotification(BoundaryFailure.SignedOut.message(), NotificationType.WARNING).also { prompt ->
                prompt.addAction(NotificationAction.createSimpleExpiring("Sign in") { signIn(projectRef?.get()) })
                prompt.whenExpired {
                    synchronized(lock) {
                        if (shown === prompt) shown = null
                    }
                }
                shown = prompt
            }
        }
        notification.notify(target)
    }

    private fun signIn(project: Project?) {
        if (!signingIn.compareAndSet(false, true)) return
        scope.launch(Dispatchers.EDT) {
            try {
                val failure = SignIn.run(project?.takeUnless { it.isDisposed })
                val notification = if (failure == null) {
                    group().createNotification("Signed in to Boundary. Reconnect to continue.", NotificationType.INFORMATION)
                } else {
                    group().createNotification(failure.message(), NotificationType.ERROR)
                }
                notification.notify(project?.takeUnless { it.isDisposed })
            } finally {
                signingIn.set(false)
            }
        }
    }

    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup("Boundary") // same group as the settings page
}
