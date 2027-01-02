package eu.wohlben.qits.landing

import eu.wohlben.qits.integrations.android.agents.AgentsClient
import eu.wohlben.qits.integrations.android.pitch.AgentImageClient
import eu.wohlben.qits.integrations.android.pitch.PitchOverlayController
import eu.wohlben.qits.integrations.android.work.RefinerWorkClient
import eu.wohlben.qits.integrations.android.work.RefinerWorkController
import eu.wohlben.qits.landing.api.EstateApi
import eu.wohlben.qits.landing.auth.AuthSession
import eu.wohlben.qits.landing.auth.BearerInterceptor
import eu.wohlben.qits.landing.auth.NotSignedInException
import eu.wohlben.qits.landing.auth.SessionStore
import eu.wohlben.qits.landing.auth.TokenClient
import eu.wohlben.qits.landing.enroll.FakeKeyWrapper
import eu.wohlben.qits.landing.enroll.Fixtures
import eu.wohlben.qits.landing.panes.Panes
import eu.wohlben.qits.landing.panes.PaneChoices
import eu.wohlben.qits.landing.releases.ReleaseClient
import eu.wohlben.qits.landing.tunnel.EdgeWatch
import eu.wohlben.qits.landing.tunnel.FakeTunnelCore
import eu.wohlben.qits.landing.tunnel.TunnelController
import eu.wohlben.qits.landing.tunnel.TunnelCredentials
import eu.wohlben.qits.landing.tunnel.TunnelHttp
import eu.wohlben.qits.landing.work.WorkClient
import eu.wohlben.qits.landing.work.WorkFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The estate behind the tunnel: one MockWebServer for every service, behind a [ConnectProxy] that
 * stands where the tunnel core's does. The app's own client goes through it, as on a phone: the real
 * [TunnelController] and [TunnelHttp], CONNECT to `<app>.qits.example.test`, TLS, and the session's
 * bearer. The answers have the shape of the providers' golden masters. No tunnel is brought up.
 * It answers by readable ids alone: a call that names anything by a technical id is a 404.
 * [storedSlug]: the project the phone remembers from before.
 */
class FakeEstate(directory: File, storedSlug: String? = null) : AutoCloseable {
    /** A call as a service saw it. */
    data class Call(val method: String, val host: String, val path: String, val query: String?, val bearer: String?, val body: String)

    val calls = CopyOnWriteArrayList<Call>()

    /** Raw request bytes captured by `POST /workspaces/agent/{id}/images`. */
    val uploadedImages = CopyOnWriteArrayList<Pair<String, ByteArray>>()

    /** JSON listings for `GET /workspaces/agent/{agentId}/images`, keyed by `agentId`. */
    val agentImageListings = ConcurrentHashMap<String, String>()

    /** Raw PNG bytes for `GET /workspaces/agent/{agentId}/images/{imageId}/pitches/{version}/image`, keyed by `"$agentId/$imageId/$version"`. */
    val pitchImages = ConcurrentHashMap<String, ByteArray>()

    /** Answers for [answer]: `METHOD path` to (status, body); one set here replaces the usual one. */
    val overrides = ConcurrentHashMap<String, Pair<Int, String>>()

    /** The fold the waiting request is on; a new one makes an approval of the old one a 409. */
    @Volatile
    var fold = FOLD

    @Volatile
    var approved = false

    /** Whether the answers of qits-projects and qits-release carry their technical ids beside the readable ones. */
    @Volatile
    var technicalIds = true

    /** The phone at the nodes: whether it was removed (null: not known to the nodes). */
    @Volatile
    var deviceRemoved: Boolean? = false

    /** Runs before a call is answered: a test that holds it back holds the answer back. */
    @Volatile
    var beforeAnswer: (Call) -> Unit = {}

    /** Published `@changelog/qits-landing-kotlinapp` markdown by version. */
    val changelogs = ConcurrentHashMap(
        mapOf(
            "2026.1231.212113" to "## Fixes\n\n- Previous baseline fix\n\nassociated tickets: `qits-6000`\n",
            "2027.101.905" to "## Fixes\n\n- Improved tunnel retry handling\n\nassociated tickets: `qits-6105`\n",
            "2027.101.1532" to "## Features\n\n- Added multi-version release notes\n\nassociated tickets: `qits-6110`\n",
            "2.0" to "## Features\n\n- Updated to 2.0\n\nassociated tickets: `qits-6110`\n",
        ),
    )

    /** Optional `release.request.qualified-id` metadata by version for `@changelog/qits-landing-kotlinapp`. */
    val changelogReleaseRequests = ConcurrentHashMap(
        mapOf(
            "2026.1231.212113" to "qits-rr-40",
            "2027.101.905" to "qits-rr-41",
            "2027.101.1532" to "qits-rr-42",
        ),
    )

    private val comments = CopyOnWriteArrayList(
        listOf(
            comment("c-1", "dev", null, "It answers 500 when the range holds no invoice."),
            comment("c-2", "desk", "demo-1", "On it."),
        ),
    )

    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("*.qits.$DOMAIN").addSubjectAlternativeName("nodes.$DOMAIN").build()
    private val server = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory())
        protocols = listOf(Protocol.HTTP_1_1)
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = serve(request)
        }
        start()
    }

    val proxy = ConnectProxy(server.port)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val core = FakeTunnelCore(proxy.port)
    val tunnel = TunnelController(core, { TunnelCredentials("{}", "k") }, scope)

    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()

    /** A client that trusts the estate's certificate: what the app builds its own from. */
    fun trusting(): OkHttpClient = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()

    val edge = EdgeWatch(tunnel)
    private val http = TunnelHttp.client(tunnel, trusting()).newBuilder().addInterceptor(edge).build()
    private val store = SessionStore(File(directory, "fake-estate-session.json"), FakeKeyWrapper()).apply { save("refresh-1") }
    val session = AuthSession(TokenClient(http, "https://idp.qits.$DOMAIN/idp/token".toHttpUrl()), store).apply { restore() }
    private val authenticated = http.newBuilder().addInterceptor(BearerInterceptor(session)).build()

    val choice = object : PaneChoices {
        override var slug: String? = storedSlug
        override var workFilter = WorkFilter.IN_PROGRESS
    }
    private val isSignedOutError: (Throwable) -> Boolean = { it is NotSignedInException }
    val panes = Panes(
        work = WorkClient(EstateApi(authenticated, WorkClient.base(DOMAIN))),
        releases = ReleaseClient(EstateApi(authenticated, ReleaseClient.base(DOMAIN))),
        agentsClient = AgentsClient(authenticated, AgentsClient.base(DOMAIN), isSignedOutError),
        scope = scope,
        choice = choice,
    )
    val agentImages = AgentImageClient(authenticated, AgentsClient.base(DOMAIN), isSignedOutError)
    val pitchOverlay = PitchOverlayController(
        fetcher = agentImages,
        scope = scope,
        pollIntervalMs = 0L,
    )
    val refinerWork = RefinerWorkController(
        api = RefinerWorkClient(authenticated, RefinerWorkClient.base(DOMAIN), isSignedOutError),
        scope = scope,
    )

    /** Qualified ids currently assigned to `refiner` for the `demo` project in [FakeEstate]. */
    val refinerWorkIds = CopyOnWriteArrayList(listOf("demo-6", "demo-7"))

    /** The phone was removed: the edge dropped its peer, so nothing gets through any more. */
    fun dropPeer() {
        core.handshakeUnix = { 0 }
        proxy.silent = true
        proxy.hangUp()
    }

    /** It is reachable again: the phone was only offline. */
    fun comeBack() {
        core.handshakeUnix = { System.currentTimeMillis() / 1000 }
        proxy.silent = false
    }

    /** How often `METHOD path` was called. */
    fun count(call: String): Int = calls.count { "${it.method} ${it.path}" == call }

    override fun close() {
        scope.cancel()
        proxy.close()
        server.close()
    }

    private fun serve(request: RecordedRequest): MockResponse {
        val bodyBytes = request.body?.toByteArray() ?: ByteArray(0)
        val isImageUpload = request.method == "POST" &&
            request.url.encodedPath.startsWith("/workspaces/agent/") &&
            request.url.encodedPath.endsWith("/images")
        val call = Call(
            method = request.method,
            host = request.headers["Host"].orEmpty().substringBefore(':'),
            path = request.url.encodedPath,
            query = request.url.encodedQuery,
            bearer = request.headers["Authorization"],
            body = if (isImageUpload) "<${bodyBytes.size} bytes>" else bodyBytes.decodeToString(),
        )
        calls += call
        if (isImageUpload) {
            val agentId = call.path.removePrefix("/workspaces/agent/").removeSuffix("/images")
            uploadedImages += agentId to bodyBytes
        }
        beforeAnswer(call)
        if (call.host == "workspaces.qits.$DOMAIN" && call.method == "GET") {
            val pitchPng = parsePitchImageRoute(call.path)
            if (pitchPng != null) {
                if (call.bearer != "Bearer access-1") {
                    return MockResponse.Builder()
                        .code(401)
                        .addHeader("Content-Type", "application/json")
                        .body("""{"message":"Not Authorized"}""")
                        .build()
                }
                val (agentId, imageId, version) = pitchPng
                val bytes = pitchImages["$agentId/$imageId/$version"]
                return if (bytes != null) {
                    MockResponse.Builder()
                        .code(200)
                        .addHeader("Content-Type", "image/png")
                        .body(Buffer().write(bytes))
                        .build()
                } else {
                    MockResponse.Builder()
                        .code(404)
                        .addHeader("Content-Type", "application/json")
                        .body("""{"message":"no such pitch image"}""")
                        .build()
                }
            }
        }
        val (code, answered) = overrides["${call.method} ${call.path}"] ?: answer(call)
        val isMarkdown = call.path.endsWith(".md")
        val contentType = if (isMarkdown) "text/markdown; charset=utf-8" else "application/json"
        val body = if (isMarkdown || technicalIds) answered else answered.replace(TECHNICAL_ID, "")
        return MockResponse.Builder().code(code).addHeader("Content-Type", contentType).body(body).build()
    }

    private fun answer(call: Call): Pair<Int, String> {
        if (call.host == "idp.qits.$DOMAIN") {
            return 200 to """{"access_token":"access-1","token_type":"Bearer","expires_in":900,"refresh_token":"refresh-2"}"""
        }
        // Unauthenticated probe URL used by HttpsWayTrial.
        if (call.host == "nodes.$DOMAIN" && call.path == "/nodes/api/device-entrance") {
            return 200 to Fixtures.entrance(true)
        }
        if (call.bearer != "Bearer access-1") return 401 to """{"message":"Not Authorized"}"""
        // A door of a request is told the project the names are of.
        if (call.path.startsWith(DOORS) && call.query != "project=demo") return 404 to """{"message":"no project: ${call.query}"}"""
        if (call.host == "registry.qits.$DOMAIN" && call.method == "GET") {
            if (call.path == CHANGELOG_VERSIONS) {
                if (changelogs.isEmpty()) return 404 to "no such docs site: @changelog/qits-landing-kotlinapp"
                val entries = changelogs.keys.sorted().joinToString(",") { version ->
                    val rrId = changelogReleaseRequests[version]
                    val metadata = if (rrId != null) {
                        ""","metadata":{"git.repository.name":"qits-landing-kotlinapp","release.request.qualified-id":"$rrId"}"""
                    } else {
                        ""
                    }
                    """{"name":"@changelog/qits-landing-kotlinapp","version":"$version","fileCount":1,"totalBytes":${changelogs[version]?.length ?: 0},"publishedAt":"2027-01-01T00:16:01Z"$metadata}"""
                }
                return 200 to """{"name":"@changelog/qits-landing-kotlinapp","versions":[$entries]}"""
            }
            if (call.path.startsWith("$CHANGELOG_VERSIONS/-/") && call.path.endsWith("/CHANGELOG.md")) {
                val version = call.path.removePrefix("$CHANGELOG_VERSIONS/-/").removeSuffix("/CHANGELOG.md")
                val md = changelogs[version]
                return if (md != null) 200 to md else 404 to "no such changelog version: $version"
            }
        }
        if (call.host == "workspaces.qits.$DOMAIN" && call.method == "GET") {
            if (call.path.startsWith("/workspaces/agent/") && call.path.endsWith("/images")) {
                val agentId = call.path.removePrefix("/workspaces/agent/").removeSuffix("/images")
                if (!agentId.contains('/')) {
                    return 200 to (agentImageListings[agentId] ?: """{"images":[]}""")
                }
            }
        }
        if (call.host == "workspaces.qits.$DOMAIN" && call.method == "POST") {
            if (call.path.startsWith("/workspaces/agent/") && call.path.endsWith("/images")) {
                return 201 to """{"path":"/workspace/.qits-images/0193a1b2-capture.png"}"""
            }
            if (call.path.startsWith("/workspaces/api/agents/") && call.path.endsWith("/prompt")) {
                val agentId = call.path.removePrefix("/workspaces/api/agents/").removeSuffix("/prompt")
                return 200 to """{"agentId":"$agentId","delivered":true,"launched":false,"resumed":false,"detail":"Queued for running agent"}"""
            }
        }
        return when ("${call.host.substringBefore('.')} ${call.method} ${call.path}") {
            // The self-update's check (qits-5197): nothing newer than the app under test.
            "registry GET $APK_LATEST" -> 200 to """{"name":"qits-landing-kotlinapp","version":"1.0","versionCode":1,
                "sha256":"${"0".repeat(64)}","sizeBytes":1,"url":"https://registry.qits.$DOMAIN/artifacts/apk/qits-landing-kotlinapp/latest"}"""
            "nodes GET $DEVICE" -> deviceRemoved?.let { 200 to Fixtures.device(it) } ?: (404 to """{"code":"unknown-device","message":"no such device"}""")
            "nodes GET $DEVICE/connection" -> 200 to Fixtures.nodesConnection(domain = DOMAIN)
            "projects GET $PROJECTS" -> 200 to """{"entries":[{"project":{"id":"p-1","name":"Demo","slug":"demo"}},
                {"project":{"id":"p-2","name":"Other","slug":"other"}}]}"""
            "projects GET $PROJECTS/demo/work" -> if (call.query?.contains("assignee=refiner") == true) {
                200 to refinerWorkListJson()
            } else {
                200 to WORK
            }
            "projects GET $PROJECTS/other/work" -> 200 to """{"entities":[]}"""
            "projects GET $WORKERS" -> 200 to WORKERS_JSON
            "projects GET $REFINER_ITEM_6" -> 200 to REFINER_TICKET_6
            "projects GET $REFINER_ITEM_7" -> 200 to REFINER_TICKET_7
            "projects PATCH $REFINER_ITEM_6" -> handleRefinerPatch("demo-6", call.body)
            "projects PATCH $REFINER_ITEM_7" -> handleRefinerPatch("demo-7", call.body)
            "workspaces GET $AGENTS" ->
                if (call.query == "state=ACTIVE") 200 to AGENTS_JSON
                else 400 to """{"message":"missing state=ACTIVE"}"""
            "projects GET $ITEM" -> 200 to TICKET
            "projects GET $ITEM/comments" -> 200 to """{"entries":[${comments.joinToString(",") { """{"comment":$it}""" }}]}"""
            "projects POST $ITEM/comments" -> {
                val body = call.body.substringAfter("\"body\":\"").substringBeforeLast("\"")
                val added = comment("c-${comments.size + 1}", "dev", null, body)
                comments += added
                200 to """{"comment":$added}"""
            }
            "release GET $REQUESTS" -> 200 to """{"requests":[${request("demo-rr-1", "NOT_REQUIRED", required = false, now = "build/build and test")},
                ${request("demo-rr-3", "NOT_REQUIRED", required = false, state = "REJECTED", now = "PUSH: Rejected: a test failed")},
                ${waiting()},${request("demo-rr-0", "APPROVED", required = true, state = "FINALIZED")}]}"""
            "release GET $REQUESTS/demo-rr-1" -> 200 to """{"request":${request("demo-rr-1", "NOT_REQUIRED", required = false)}}"""
            "release GET $UNGATED/changes" -> 200 to """{"mergedSha":"$fold","files":[],"truncated":false}"""
            "release GET $UNGATED/approval-eligibility" -> 200 to """{"eligibility":{"eligibleRequirementIds":[]}}"""
            "release GET $REQUESTS/demo-rr-2" -> 200 to """{"request":${waiting()}}"""
            "release GET $REQUEST/changes" -> 200 to """{"mergedSha":"$fold","base":"b","files":[
                {"path":"docs/ranges.md","changeType":"ADDED","oldPath":null},
                {"path":"src/export.go","changeType":"RENAMED","oldPath":"src/csv.go"}],"truncated":false,"total":2,"detail":null}"""
            "release GET $REQUEST/approval-eligibility" -> 200 to """{"eligibility":{"viewer":"dev","eligibleRequirementIds":["manual-review"]}}"""
            "release POST $REQUEST/approve" ->
                if (call.body != """{"mergedSha":"$fold"}""") {
                    409 to """{"message":"The request moved to another fold."}"""
                } else {
                    approved = true
                    200 to """{"request":${waiting()}}"""
                }
            else -> 404 to """{"message":"no ${call.method} ${call.path}"}"""
        }
    }

    private fun refinerWorkListJson(): String {
        val entries = refinerWorkIds.mapNotNull { id ->
            when (id) {
                "demo-6" -> """{"id":"r6","qualifiedId":"demo-6","title":"Refine mobile dock layout","archetype":"TICKET","ticketType":"FEATURE","status":"REFINING","assignee":"refiner","assigneeType":"AGENT","projectSlug":"demo"}"""
                "demo-7" -> """{"id":"r7","qualifiedId":"demo-7","title":"Polish release notes copy","archetype":"TICKET","ticketType":"TASK","status":"REFINING","assignee":"refiner","assigneeType":"AGENT","projectSlug":"demo"}"""
                else -> null
            }
        }
        return """{"entities":[${entries.joinToString(",")}]}"""
    }

    private fun handleRefinerPatch(qualifiedId: String, body: String): Pair<Int, String> {
        if (qualifiedId !in refinerWorkIds) {
            return 409 to """{"message":"$qualifiedId is no longer assigned to refiner."}"""
        }
        val assignedToNull = body.contains(""""assignee":null""")
        val nextAssignee = if (assignedToNull) {
            null
        } else {
            Regex(""""assignee"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.getOrNull(1)
        }
        refinerWorkIds.remove(qualifiedId)
        val status = if (assignedToNull) "READY_FOR_DEV" else "REFINING"
        val assigneeJson = nextAssignee?.let { "\"$it\"" } ?: "null"
        return 200 to """{"qualifiedId":"$qualifiedId","status":"$status","assignee":$assigneeJson}"""
    }

    private fun parsePitchImageRoute(path: String): Triple<String, String, String>? {
        if (!path.startsWith("/workspaces/agent/") || !path.endsWith("/image")) return null
        val segments = path.removePrefix("/workspaces/agent/").split('/')
        // Expected: [agentId, "images", imageId, "pitches", version, "image"]
        if (segments.size != 6 || segments[1] != "images" || segments[3] != "pitches" || segments[5] != "image") {
            return null
        }
        return Triple(segments[0], segments[2], segments[4])
    }

    private fun waiting() = request("demo-rr-2", if (approved) "APPROVED" else "WAITING", required = true)

    private fun request(id: String, approval: String, required: Boolean, state: String = "FOLDED", now: String? = null) = """{"id":"$id-id","repoId":"r-1","repoName":"${if (id == "demo-rr-2") "demo-service" else "$id-repo"}",
        "qualifiedId":"$id","state":"$state","now":${now?.let { "\"$it\"" }},"mergedSha":"$fold","detail":null,"approvalRequired":$required,"approvalState":"$approval",
        "sources":[{"name":"main"},{"name":"ticket/demo-1"}],"approvalRequirements":${
        if (required) """[{"id":"manual-review","reason":"a person reviews every release","detail":[],"satisfied":$approved}]""" else "[]"
    }}"""

    private fun comment(id: String, author: String, agentOf: String?, body: String) =
        """{"id":"$id","author":"$author","authorAgentOf":${agentOf?.let { "\"$it\"" }},"body":"$body","createdAt":"2026-01-01T00:00:00Z"}"""

    companion object {
        const val DOMAIN = "example.test"
        const val APK_LATEST = "/artifacts/apk/qits-landing-kotlinapp/latest.json"
        const val CHANGELOG_VERSIONS = "/artifacts/docs/docs/@changelog/qits-landing-kotlinapp"
        const val FOLD = "1111111111111111111111111111111111111111"
        const val MOVED_FOLD = "2222222222222222222222222222222222222222"
        const val PROJECTS = "/projects/api/projects"
        const val WORKERS = "/projects/api/workers"
        const val AGENTS = "/workspaces/api/agents"
        const val ITEM = "/projects/api/work/demo-4"
        const val REFINER_ITEM_6 = "/projects/api/work/demo-6"
        const val REFINER_ITEM_7 = "/projects/api/work/demo-7"
        const val REQUESTS = "/release/api/projects/demo/release-requests"
        private const val DOORS = "/release/api/repositories/"
        const val REQUEST = "${DOORS}-/release-requests/demo-rr-2"

        /** The request without an approval gate. */
        const val UNGATED = "${DOORS}-/release-requests/demo-rr-1"

        /** A member of an answer that is a technical id; a requirement's id is a readable one. */
        private val TECHNICAL_ID = Regex(""""(id|repoId|parent)":(null|"(?!manual-review)[^"]*"),""")

        const val DEVICE = "/nodes/api/devices/${Fixtures.PEER_ID}"

        const val WORK = """{"entities":[
            {"id":"e","qualifiedId":"demo-1","title":"Exports","archetype":"EPIC","status":"IMPLEMENTING","parent":null,"parentQualifiedId":null,"priority":0,"blocked":false,"unmetNeeds":0},
            {"id":"f","qualifiedId":"demo-2","title":"CSV export","archetype":"FEATURE","status":"READY_FOR_DEV","parent":"e","parentQualifiedId":"demo-1","priority":0,"blocked":null,"unmetNeeds":0},
            {"id":"t","qualifiedId":"demo-4","title":"An empty range answers 500","archetype":"TICKET","status":"VERIFYING","parent":null,"parentQualifiedId":null,"priority":0,"blocked":false,"unmetNeeds":1},
            {"id":"r","qualifiedId":"demo-5","title":"Only reported","archetype":"TICKET","status":"REPORTED","parent":null,"parentQualifiedId":null,"priority":0,"blocked":false,"unmetNeeds":0}]}"""
        private const val TICKET = """{"id":"t","qualifiedId":"demo-4","title":"An empty range answers 500","archetype":"TICKET","status":"VERIFYING",
            "description":null,"impetus":"Ranges without an invoice fail.","assignee":"dev","blocked":false,
            "acceptanceCriteria":["An empty range is an empty file."],
            "needs":[{"qualifiedId":"demo-3","title":"Shared ranges","status":"VERIFIED","currentStatus":"REFINED","met":false}]}"""

        private const val REFINER_TICKET_6 = """{"id":"r6","qualifiedId":"demo-6","title":"Refine mobile dock layout","archetype":"TICKET","ticketType":"FEATURE","status":"REFINING",
            "assignee":"refiner","assigneeType":"AGENT","projectSlug":"demo",
            "impetus":"Keep integration dock controls reachable on phones.",
            "description":"Shared Android dock exposes capture and Refiner Work controls.",
            "acceptanceCriteria":["Dock lists active refiner items.","Read-only dialog offers Assign and Unassign."]}"""

        private const val REFINER_TICKET_7 = """{"id":"r7","qualifiedId":"demo-7","title":"Polish release notes copy","archetype":"TICKET","ticketType":"TASK","status":"REFINING",
            "assignee":"refiner","assigneeType":"AGENT","projectSlug":"demo",
            "impetus":"Keep release summaries scannable.",
            "description":"Tighten headings and spacing.",
            "acceptanceCriteria":["Release notes render clearly."]}"""

        const val WORKERS_JSON = """{"workers":[
            {"id":"w-45","name":"worker-45","state":"WORKING","runState":"RUNNING","createdAt":"2027-01-01T08:00:00Z"},
            {"id":"w-46","name":"worker-46","state":"WORKING","runState":"RUNNING","createdAt":"2027-01-02T09:00:00Z"}]}"""

        const val AGENTS_JSON = """{"agents":[
            {"agentId":"00000000-0000-4000-8000-0000000000a1","workspaceRowId":1,"repositoryName":"demo","repositoryProjectSlug":"demo","entityId":"demo-4","entityTitle":"An empty range answers 500","entityStatus":"VERIFYING","state":"ACTIVE","runState":"RUNNING","harness":"AGY","sessionName":"1/2 demo-4 Fix empty ranges","activity":"IDLE","phase":"READY"},
            {"agentId":"00000000-0000-4000-8000-0000000000a2","workspaceRowId":2,"repositoryName":"other","repositoryProjectSlug":"other","entityId":"other-9","entityTitle":"Close the books of the quarter","entityStatus":"IMPLEMENTING","state":"ACTIVE","runState":"RUNNING","harness":"CLAUDE","waitingOn":"release request demo-rr-2","phase":"READY"},
            {"agentId":"00000000-0000-4000-8000-0000000000a3","projectSlug":"demo","name":"adhoc-amber-fox","displayName":"Ad hoc 1","adhoc":true,"host":"devbox","state":"ACTIVE","runState":"STOPPED","harness":"AGY","phase":"STOPPED"}]}"""
    }
}
