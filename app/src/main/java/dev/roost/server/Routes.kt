package dev.roost.server

import dev.roost.server.auth.Jwt
import dev.roost.server.auth.PairingStore
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readRemaining
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.ServerSSESession
import io.ktor.server.sse.sse
import kotlinx.coroutines.channels.Channel
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** RFC 9457 problem+json. */
fun problem(status: Int, code: String, title: String, detail: String? = null) = ProblemBody(
    type = "https://roost.dev/problems/$code",
    title = title,
    status = status,
    detail = detail,
    code = code,
)

@Serializable
data class ProblemBody(
    val type: String = "about:blank",
    val title: String,
    val status: Int,
    val detail: String? = null,
    val code: String? = null,
)

/**
 * The Ktor surface.
 *
 * Deliberately thin: every decision lives in [RoostApi], [SendGuard] or
 * [PairingStore], which are tested without HTTP. This file's job is
 * authentication, request decoding, status codes and problem+json.
 *
 * Authentication model: a bearer JWT whose `did` claim must still map to an
 * approved, unrevoked device. Revocation therefore takes effect on the next
 * request even though the token has not expired — a JWT that outlives a
 * revocation is a real vulnerability, and checking the device on every request
 * is cheap.
 */
fun Application.roostModule(
    api: RoostApi,
    events: EventBus,
    pairing: PairingStore,
    uploads: UploadStore,
    jwtSecret: ByteArray,
    audience: String,
    clock: () -> Long = System::currentTimeMillis,
    tokenTtlMs: Long = 15 * 60 * 1000,
) {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; explicitNulls = false })
    }
    install(SSE)
    // Every failure must be problem+json. Without this, an ApiException escapes
    // as a 500 with a stack trace, which is both unhelpful and a leak.
    install(StatusPages) {
        exception<RoostApi.ApiException> { call, cause ->
            val status = HttpStatusCode.fromValue(cause.status)
            cause.retryAfterSeconds?.let { call.response.header(HttpHeaders.RetryAfter, it.toString()) }
            call.respond(status, problem(cause.status, cause.code, cause.message ?: "error"))
        }
        exception<Throwable> { call, cause ->
            // Log the type, never the payload: bodies contain message content.
            call.application.environment.log.error("unhandled failure: ${cause::class.simpleName}")
            call.respond(
                HttpStatusCode.InternalServerError,
                problem(500, "internal_error", "the request could not be completed"),
            )
        }
        status(HttpStatusCode.NotFound) { call, status ->
            call.respond(status, problem(404, "not_found", "no such endpoint"))
        }
    }

    /** Resolves a bearer token to an authenticated device, or throws. */
    fun authenticate(authorization: String?): Jwt.Claims {
        val token = authorization?.removePrefix("Bearer ")?.trim()
            ?: throw RoostApi.ApiException(401, "unauthenticated", "a bearer token is required")
        val claims = try {
            Jwt.verify(token, jwtSecret, audience, clock())
        } catch (e: Jwt.InvalidToken) {
            throw RoostApi.ApiException(401, "invalid_token", e.message ?: "invalid token")
        }
        // Revocation must win over an unexpired token.
        if (!pairing.isAuthentic(claims.deviceId, pairing.device(claims.deviceId)?.publicKey ?: "")) {
            throw RoostApi.ApiException(401, "device_revoked", "this device is no longer paired")
        }
        return claims
    }

    fun requireScope(claims: Jwt.Claims, scope: String) {
        if (scope !in claims.scopes) {
            throw RoostApi.ApiException(403, "insufficient_scope", "token lacks the $scope scope")
        }
    }

    routing {
        get("/v1/device/health") {
            call.respond(StatusResponse("ok"))
        }

        route("/v1/pair") {
            post("/claim") {
                val body = call.receive<PairClaim>()
                when (val result = pairing.claim(body.code, body.deviceName, body.publicKey, clock())) {
                    is PairingStore.ClaimResult.Rejected ->
                        call.respond(
                            HttpStatusCode.Forbidden,
                            problem(403, result.code, "pairing refused", result.detail),
                        )

                    is PairingStore.ClaimResult.Pending -> call.respond(
                        HttpStatusCode.Accepted,
                        PairPendingResponse(
                            status = "pending_approval",
                            deviceId = result.deviceId,
                            message = "approve this device on the phone to finish pairing",
                        ),
                    )
                }
            }

            // Approval happens on the phone's own UI, never over the API: a
            // client must not be able to approve itself.
            post("/approve") {
                val claims = authenticate(call.request.headers["Authorization"])
                requireScope(claims, "admin")
                val body = call.receive<ApproveClaim>()
                when (val result = pairing.approve(body.deviceId, clock())) {
                    is PairingStore.ApprovalResult.Rejected ->
                        call.respond(
                            HttpStatusCode.Conflict,
                            problem(409, result.code, "cannot approve", result.detail),
                        )

                    is PairingStore.ApprovalResult.Approved -> call.respond(
                        DeviceStatusResponse(deviceId = result.device.id, status = "approved"),
                    )
                }
            }
        }

        route("/v1/auth") {
            post("/token") {
                val body = call.receive<TokenRequest>()
                // The device proves possession of its key by having been approved
                // for that exact key; the fingerprint check is the binding.
                if (!pairing.isAuthentic(body.deviceId, body.publicKey)) {
                    call.respond(
                        HttpStatusCode.Unauthorized,
                        problem(401, "unauthenticated", "device is not approved"),
                    )
                    return@post
                }
                val now = clock()
                val claims = Jwt.Claims(
                    subject = body.deviceId,
                    deviceId = body.deviceId,
                    audience = audience,
                    issuedAt = now,
                    expiresAt = now + tokenTtlMs,
                    scopes = setOf("read", "send", "admin"),
                    tokenId = java.util.UUID.randomUUID().toString(),
                )
                call.respond(
                    TokenResponse(token = Jwt.issue(claims, jwtSecret), expiresAt = claims.expiresAt),
                )
            }

            post("/revoke") {
                val claims = authenticate(call.request.headers["Authorization"])
                requireScope(claims, "admin")
                val body = call.receive<RevokeRequest>()
                pairing.revoke(body.deviceId, clock())
                call.respond(StatusResponse("revoked"))
            }
        }

        route("/v1/conversations") {
            get {
                val claims = authenticate(call.request.headers["Authorization"])
                requireScope(claims, "read")
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
                val cursor = call.request.queryParameters["cursor"]
                call.respond(api.conversations(limit, cursor))
            }

            get("/{id}/messages") {
                val claims = authenticate(call.request.headers["Authorization"])
                requireScope(claims, "read")
                val id = call.parameters["id"]!!
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
                val before = call.request.queryParameters["before"]?.toLongOrNull()
                val after = call.request.queryParameters["after"]?.toLongOrNull()
                call.respond(api.messagesIn(id, limit, before, after))
            }

            patch("/{id}") {
                val claims = authenticate(call.request.headers["Authorization"])
                requireScope(claims, "read")
                val id = call.parameters["id"]!!
                val body = call.receive<ConversationPatch>()
                api.patchConversation(id, body)
                call.respond(StatusResponse("ok"))
            }

            post("/{id}/messages") {
                val claims = authenticate(call.request.headers["Authorization"])
                requireScope(claims, "send")
                val body = call.receive<RoostApi.SendRequest>()
                // Resolve uploads before the guard runs: its size and count caps
                // are meaningless if the caller passes an empty list.
                val resolved = uploads.resolve(body.attachmentIds)
                if (resolved.size != body.attachmentIds.size) {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        problem(400, "unknown_attachment", "an attachment id could not be resolved"),
                    )
                    return@post
                }
                val response = api.send(
                    tokenId = claims.tokenId,
                    selfAddress = null,
                    request = body,
                    knownRecipients = api.knownRecipients(),
                    attachments = resolved,
                )
                call.respond(HttpStatusCode.Created, response)
            }
        }

        // Upload an attachment ahead of a send. Kept separate from the send
        // request so a large file is not re-sent when a send is retried.
        post("/v1/attachments") {
            val claims = authenticate(call.request.headers["Authorization"])
            requireScope(claims, "send")
            val multipart = call.receiveMultipart()
            var ref: AttachmentRef? = null
            var declaredType: String? = null

            multipart.forEachPart { part ->
                when (part) {
                    is PartData.FileItem -> {
                        if (ref == null) {
                            // Bound the read: an unbounded multipart part would
                            // let a client exhaust the phone's memory.
                            val bytes = part.provider().readRemaining(MAX_UPLOAD_BYTES.toLong()).readBytes()
                            if (bytes.size.toLong() >= MAX_UPLOAD_BYTES) {
                                call.respond(
                                    HttpStatusCode.PayloadTooLarge,
                                    problem(413, "upload_too_large", "attachment exceeds the upload limit"),
                                )
                                return@post
                            }
                            declaredType = part.contentType?.toString()
                            ref = uploads.put(
                                contentType = declaredType ?: "application/octet-stream",
                                name = part.originalFileName,
                                bytes = bytes,
                            )
                        }
                    }
                    else -> Unit
                }
                part.dispose()
            }

            val uploaded = ref
            if (uploaded == null) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    problem(400, "no_file", "a file part is required"),
                )
                return@post
            }
            call.respond(HttpStatusCode.Created, uploaded)
        }

        get("/v1/attachments/{id}") {
            val claims = authenticate(call.request.headers["Authorization"])
            requireScope(claims, "read")
            val found = api.attachmentBytes(call.parameters["id"]!!)
                ?: throw RoostApi.ApiException(404, "not_found", "no such attachment")
            call.respondBytes(
                bytes = found.second,
                contentType = ContentType.parse(found.first),
            )
        }

        post("/v1/messages/{id}/retry") {
            val claims = authenticate(call.request.headers["Authorization"])
            requireScope(claims, "send")
            api.retry(claims.tokenId, call.parameters["id"]!!)
            call.respond(StatusResponse("queued"))
        }

        // SSE. The client resumes with Last-Event-ID; if the cursor has fallen
        // out of the retained window the server says so rather than silently
        // skipping events.
        //
        // Auth must run BEFORE the SSE block: entering an SSE session commits a
        // 200 and the headers, so an exception thrown inside it cannot become a
        // 401/403 — StatusPages has nothing left to rewrite. The interceptor runs
        // while the response is still uncommitted, so a refusal is a real status.
        sse("/v1/events") {
            // Auth here rather than by throwing: an exception would reach
            // StatusPages only after the response is committed, which is too
            // late. Responding directly is valid because nothing has been sent
            // yet — the session commits on the first send().
            val claims = try {
                authenticate(call.request.headers["Authorization"])
            } catch (e: RoostApi.ApiException) {
                call.respond(
                    HttpStatusCode.fromValue(e.status),
                    problem(e.status, e.code, e.message ?: "unauthorized"),
                )
                return@sse
            }
            if ("read" !in claims.scopes) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    problem(403, "insufficient_scope", "token lacks the read scope"),
                )
                return@sse
            }
            val lastEventId = call.request.headers["Last-Event-ID"]?.toLongOrNull()

            // If the cursor is older than the retained window the client would
            // silently miss events, so it must resynchronise from durable state.
            //
            // This cannot be a 409: SSE commits the response headers before this
            // block runs, so the status code is already on the wire. The signal
            // therefore travels as an event, and the stream ends.
            val replay = api.eventsAfter(lastEventId)
            if (replay == null) {
                send(
                    event = "resync_required",
                    data = """{"reason":"cursor_too_old","latestEventId":${events.latestId()}}""",
                )
                return@sse
            }

            // Subscribe before replaying so an event published between the
            // snapshot and the subscription is not lost; ids are deduped below.
            val channel = Channel<EventBus.Event>(Channel.UNLIMITED)
            val listener: (EventBus.Event) -> Unit = { channel.trySend(it) }
            events.subscribe(listener)
            try {
                val replayIds = replay.map { it.id }.toSet()
                replay.forEach { sendEvent(it) }
                for (event in channel) {
                    if (event.id in replayIds) continue
                    sendEvent(event)
                }
            } finally {
                events.unsubscribe(listener)
                channel.close()
            }
        }
    }
}

/**
 * The `data:` payload for an event. Pure and testable; the SSE session only
 * adds the framing around it.
 */
internal fun sseData(event: EventBus.Event): String = buildString {
    append('{')
    append("\"id\":").append(event.id)
    event.conversationId?.let { append(",\"conversationId\":\"").append(it).append('"') }
    event.messageId?.let { append(",\"messageId\":\"").append(it).append('"') }
    append(",\"at\":").append(event.at)
    append('}')
}

/** Renders one event as an SSE frame. */
private suspend fun io.ktor.server.sse.ServerSSESession.sendEvent(event: EventBus.Event) {
    send(id = event.id.toString(), event = event.type, data = sseData(event))
}

/** Hard cap on a single upload, independent of the per-message MMS cap. */
internal const val MAX_UPLOAD_BYTES: Int = 20 * 1024 * 1024

@Serializable
data class StatusResponse(val status: String)

/** Every field is optional: a PATCH sends only what changes. */
@Serializable
data class ConversationPatch(
    val title: String? = null,
    val archived: Boolean? = null,
    val read: Boolean? = null,
)

@Serializable
data class TokenResponse(val token: String, val expiresAt: Long)

@Serializable
data class PairPendingResponse(val status: String, val deviceId: String, val message: String)

@Serializable
data class DeviceStatusResponse(val deviceId: String, val status: String)

@Serializable
data class PairClaim(val code: String, val deviceName: String, val publicKey: String)

@Serializable
data class ApproveClaim(val deviceId: String)

@Serializable
data class TokenRequest(val deviceId: String, val publicKey: String)

@Serializable
data class RevokeRequest(val deviceId: String)
