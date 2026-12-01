package dev.nightjar.mast.core.api.service.dispatch

import javax.inject.Qualifier

/**
 * Marks the dispatcher for blocking work: files, sockets, binder calls and the database. The app
 * provides it, so no module hard-codes a dispatcher and tests can replace it.
 *
 * @since apiLevel 1
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
public annotation class IoDispatcher

/**
 * Marks the dispatcher for CPU work. The app provides it, so no module hard-codes a dispatcher and
 * tests can replace it.
 *
 * @since apiLevel 1
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
public annotation class DefaultDispatcher
