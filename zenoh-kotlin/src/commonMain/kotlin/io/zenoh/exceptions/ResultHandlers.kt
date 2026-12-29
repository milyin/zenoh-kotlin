//
// Copyright (c) 2026 ZettaScale Technology
//
// This program and the accompanying materials are made available under the
// terms of the Eclipse Public License 2.0 which is available at
// http://www.eclipse.org/legal/epl-2.0, or the Apache License, Version 2.0
// which is available at https://www.apache.org/licenses/LICENSE-2.0.
//
// SPDX-License-Identifier: EPL-2.0 OR Apache-2.0
//
// Contributors:
//   ZettaScale Zenoh Team, <zenoh@zettascale.tech>
//

package io.zenoh.exceptions

import io.zenoh.jni.ErrorHandler
import io.zenoh.jni.JniErrorHandler

/**
 * Generated wrappers call a covariant error handler on failure. A handler
 * returning Nothing works for every result type, including owned handles.
 * Keep argument preparation inside runCatching too, so both JNI failures
 * and exceptions from user conversions become failed SDK Results.
 */
internal inline fun <T> zCall(
    block: (JniErrorHandler<Nothing>, ErrorHandler<Nothing>) -> T
): Result<T> = runCatching { block(throwZError0, throwZError) }

internal inline fun <T> zCall0(
    block: (JniErrorHandler<Nothing>) -> T
): Result<T> = runCatching { block(throwZError0) }

internal inline fun zCallUnit(
    block: (JniErrorHandler<Unit>, ErrorHandler<Unit>) -> Unit
): Result<Unit> = zCall(block)

internal inline fun zCallUnit0(
    block: (JniErrorHandler<Unit>) -> Unit
): Result<Unit> = zCall0(block)

internal val throwZError: ErrorHandler<Nothing> =
    ErrorHandler { message -> throw ZError(message) }

/** [throwZError] twin for binding-only-fallible wrappers. */
internal val throwZError0: JniErrorHandler<Nothing> =
    JniErrorHandler { je -> throw ZError(je ?: "native binding error") }
