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

package io.zenoh

import io.zenoh.bytes.Encoding
import io.zenoh.bytes.ZBytes
import io.zenoh.config.EntityGlobalId
import io.zenoh.config.WhatAmI
import io.zenoh.config.ZenohId
import io.zenoh.pubsub.Miss
import io.zenoh.query.Query
import io.zenoh.query.Reply
import io.zenoh.query.ReplyError
import io.zenoh.sample.Sample
import io.zenoh.scouting.Hello

// A callback can queue its argument, ignore it, or throw. Copy the buffers
// under use so none of these paths leaves a native allocation with the user.
// Only a Query needs a live owner after conversion, to send its reply.
internal fun sampleCallbackOf(
    f: (Sample) -> Unit
): io.zenoh.jni.sample.SampleCallback =
    io.zenoh.jni.sample.SampleCallback { key, payload, id, schema, kind, timestamp, express,
                                        priority, congestion, attachment, reliability, source ->
        val sample = payload.use {
            attachment.use {
                Sample.fromParts(
                    key, payload, id, schema, kind.wireValue, timestamp, express,
                    priority.wireValue, congestion.wireValue, attachment, reliability.wireValue, source
                )
            }
        }
        f(sample)
    }

internal fun sampleMissCallbackOf(
    f: (Miss) -> Unit
): io.zenoh.jni.pubsub.MissCallback =
    io.zenoh.jni.pubsub.MissCallback { miss ->
        f(Miss(EntityGlobalId(ZenohId(miss.source.zid.bytes), miss.source.eid.toUInt()), miss.nb))
    }

internal fun queryCallbackOf(
    f: (Query) -> Unit
): io.zenoh.jni.query.QueryCallback =
    io.zenoh.jni.query.QueryCallback { key, params, payload, hasEncoding, id, schema, attachment, replies, owner ->
        val query = try {
            payload.use {
                attachment.use {
                    Query.fromParts(
                        key, params, payload, if (hasEncoding) id else null,
                        schema, attachment, replies.wireValue, owner
                    )
                }
            }
        } catch (failure: Throwable) {
            owner.close()
            throw failure
        }

        try {
            f(query)
        } catch (failure: Throwable) {
            // A failed handoff (e.g. a closed channel) must finish the get.
            query.close()
            throw failure
        }
    }

internal fun replyCallbackOf(
    f: (Reply) -> Unit
): io.zenoh.jni.query.ReplyCallback =
    io.zenoh.jni.query.ReplyCallback { replier, isOk, hasSample, key, payload, id, schema, kind,
                                      timestamp, express, priority, congestion, attachment, reliability,
                                      source, hasError, errorPayload, errorId, errorSchema ->
        val result = payload.use {
            attachment.use {
                errorPayload.use {
                    require(hasSample == isOk && hasError == !isOk) { "Inconsistent reply arms" }
                    if (hasSample) {
                        Result.success(
                            Sample.fromParts(
                                key!!, payload!!, id!!, schema, kind!!.wireValue, timestamp, express!!,
                                priority!!.wireValue, congestion!!.wireValue, attachment, reliability!!.wireValue, source
                            )
                        )
                    } else {
                        val encoding = errorId?.let { Encoding(it, schema = errorSchema?.toString(Charsets.UTF_8)) }
                        Result.failure(ReplyError(ZBytes.copyFrom(errorPayload!!), encoding ?: Encoding.default()))
                    }
                }
            }
        }
        val replierId = replier?.let { EntityGlobalId(ZenohId(it.zid.bytes), it.eid.toUInt()) }
        f(Reply(replierId, result))
    }

internal fun helloCallbackOf(
    f: (Hello) -> Unit
): io.zenoh.jni.scouting.HelloCallback =
    io.zenoh.jni.scouting.HelloCallback { whatami, zid, locators ->
        f(Hello(WhatAmI.fromInt(whatami.wireValue), ZenohId(zid.bytes), locators))
    }
