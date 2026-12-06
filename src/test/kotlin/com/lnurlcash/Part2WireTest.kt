package com.lnurlcash

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import uniffi.lnurlcash_core.LnurlcashException
import uniffi.lnurlcash_core.bearerNote

/**
 * The LUD-25 Part 2 wire, through [LnurlcashClient]: a `ck1` wherever a k1
 * goes, a `cp1` wherever an output goes.
 *
 * Driven over real HTTP against a loopback server that records what it was
 * asked and answers with a canned body. The mock mint does not speak Part 2,
 * and what matters here is what leaves this library and what it accepts
 * back, which a stub of the HTTP client would not show: the requests below
 * are built by the core, cross the FFI, and go out through OkHttp exactly as
 * they would to a real mint.
 */
class Part2WireTest {

    @BeforeTest
    fun requireVectors() {
        assertTrue(Vectors.available, "conformance vectors not found at ${Vectors.directory}")
    }

    private val part2: JsonObject by lazy { Vectors.load("part2.json") }
    private val mintPubkey: String by lazy { part2.obj("mint").str("mintPubkey") }
    private val notes: List<JsonObject> by lazy {
        // the first account's wallet chain at mint.example, S/0'/0/i
        part2.array("branches")[0].jsonObject.array("accounts")[0].jsonObject.array("wallet").map { it.jsonObject }
    }
    private val domain = "mint.example"

    private val k1 = "11".repeat(32)

    @Test
    fun `an informational lookup sends the public reference alone`() {
        val body = """{"tag":"withdrawRequest","callback":"https://mint.example/w/cb",
            "minWithdrawable":21000,"maxWithdrawable":21000,"payLink":"https://mint.example/p",
            "lnurlcash":{"mintPubkey":"$mintPubkey","fees":{"base_msat":0,"ppm":0}}}"""
        CannedService(body).use { service ->
            val ours = encodeCk1(signNoteOwnership(notes[0].str("noteSecretKey"), service.url))
            val info = runBlocking {
                LnurlcashClient().fetchNoteInfo("${service.url}/w?k1=$ours&amount=21000")
            }
            assertEquals(21_000, info.maxWithdrawableMsat)
            assertEquals(ours, info.k1)
            assertEquals("GET", service.requests.single().method)
            assertEquals(noteLookupOf(ours), service.param("p"))
            assertNull(service.param("k1"))
            assertNull(service.param("amount"))
        }
    }

    @Test
    fun `a key signed for a different mint is rejected locally`() {
        CannedService("{}").use { service ->
            assertFailsWith<LnurlcashException.RequestRefused> {
                runBlocking {
                    LnurlcashClient().fetchNoteInfo("${service.url}/w?k1=${notes[0].str("ck1")}")
                }
            }
            assertTrue(service.requests.isEmpty())
        }
    }

    // ---- mutations into outputs the caller holds ----

    @Test
    fun `a ck1 rotates into a cp1, which goes in the form body`() {
        val ours = notes[4].str("ck1")
        val output = notes[1] // the note certificates[1] covers, at 21000 msat
        val certificate = part2.array("certificates")[1].jsonObject
        assertEquals(output.str("notePubkey"), certificate.str("notePubkey"))

        CannedService("""{"status":"OK","c":["${certificate.str("cs1")}"]}""").use { service ->
            val outcome = runBlocking {
                LnurlcashClient().rotateWithHash("${service.url}/w/cb", ours, output.str("cp1"))
            }
            assertTrue(outcome is MutationOutcome.Confirmed, "got $outcome")
            assertEquals(listOf(ours), service.params("k1"))
            assertEquals(output.str("cp1"), service.param("p"))
            assertEquals("POST", service.requests.single().method)
            assertTrue(service.requests.single().contentType.orEmpty().startsWith("application/x-www-form-urlencoded"))
            assertNull(service.requests.single().uri.rawQuery)
            assertNull(service.param("h"))

            // what came back checks against the output alone, as a watcher
            // would, and against the new note's ck1, as its holder would
            val signature = outcome.value.signature!!
            val id = decodeCp1(output.str("cp1"))!!
            assertTrue(verifyNoteSignatureHash(id, domain, 21_000, signature, mintPubkey))
            assertTrue(verifyNoteSignature(output.str("ck1"), domain, 21_000, signature, mintPubkey))
        }
    }

    @Test
    fun `a hash output uses the p form field`() {
        val hash = hashK1(k1)
        CannedService("""{"status":"OK","c":["aa"]}""").use { service ->
            val outcome = runBlocking {
                LnurlcashClient().rotateWithHash("${service.url}/w/cb", notes[0].str("ck1"), hash)
            }
            assertTrue(outcome is MutationOutcome.Confirmed, "got $outcome")
            assertEquals(hash, service.param("p"))
            assertNull(service.param("h"))
        }
    }

    @Test
    fun `a split preserves the output order in the form body`() {
        val cp1 = notes[1].str("cp1")
        val hash = hashK1(k1)
        val body = """{"status":"OK","c":["aa","bb"]}"""

        CannedService(body).use { service ->
            val outcome = runBlocking {
                LnurlcashClient().splitWithHash("${service.url}/w/cb", listOf(notes[0].str("ck1")), 5_000, cp1, hash)
            }
            assertTrue(outcome is MutationOutcome.Confirmed, "got $outcome")
            assertEquals(HashedSplitNotes(signature = "aa", changeSignature = "bb"), outcome.value)
            assertEquals("5000", service.param("amount"))
            assertEquals(listOf(cp1, hash), service.params("p"))
            assertEquals(null to null, service.param("h") to service.param("h2"))
        }
        // and the other way round
        CannedService(body).use { service ->
            runBlocking {
                LnurlcashClient().splitWithHash("${service.url}/w/cb", listOf(k1), 5_000, hash, cp1)
            }
            assertEquals(listOf(hash, cp1), service.params("p"))
            assertEquals(null to null, service.param("h") to service.param("h2"))
        }
    }

    @Test
    fun `a merge takes a Part 1 secret and a Part 2 note together`() {
        val ck1 = notes[0].str("ck1")
        val cp1 = notes[2].str("cp1")
        CannedService("""{"status":"OK","c":["aa"]}""").use { service ->
            val outcome = runBlocking {
                LnurlcashClient().mergeWithHash("${service.url}/w/cb", listOf(k1, ck1), cp1)
            }
            assertTrue(outcome is MutationOutcome.Confirmed, "got $outcome")
            assertEquals(listOf(k1, ck1), service.params("k1"))
            assertEquals(cp1, service.param("p"))
        }
    }

    @Test
    fun `a ck1 melts like any k1`() {
        val ck1 = notes[0].str("ck1")
        CannedService("""{"status":"OK"}""").use { service ->
            val outcome = runBlocking {
                LnurlcashClient().melt("${service.url}/w/cb", ck1, "lnbc210n1pjqrstuvwxyz")
            }
            assertTrue(outcome is MutationOutcome.Confirmed, "got $outcome")
            assertEquals(ck1, service.param("k1"))
        }
    }

    @Test
    fun `an output named by the caller leaves nothing to hand back`() {
        // A cp1 output confirmed without its certificate is Unverifiable
        // whatever the options say, and for a generated output that outcome
        // carries the secret. Here the caller named the output, so the only
        // copy of what stands behind it is the one the caller persisted before
        // the call - which is why the KDoc says so.
        CannedService("""{"status":"OK"}""").use { service ->
            val outcome = runBlocking {
                LnurlcashClient().rotateWithHash("${service.url}/w/cb", k1, notes[1].str("cp1"))
            }
            assertTrue(outcome is MutationOutcome.Unverifiable, "got $outcome")
            assertTrue(outcome.newSecrets.isEmpty(), "${outcome.newSecrets}")
        }
        // The tolerant policy preserves a no-signer legacy hash output; strict
        // reference-wallet parity refuses it, still with nothing to hand back.
        val hash = hashK1("22".repeat(32))
        CannedService("""{"status":"OK"}""").use { service ->
            val outcome = runBlocking { LnurlcashClient(requireSignatures = false).rotateWithHash("${service.url}/w/cb", k1, hash) }
            assertTrue(outcome is MutationOutcome.Confirmed, "got $outcome")
            assertNull(outcome.value.signature)
        }
        CannedService("""{"status":"OK"}""").use { service ->
            val outcome = runBlocking {
                LnurlcashClient(requireSignatures = true).rotateWithHash("${service.url}/w/cb", k1, hash)
            }
            assertTrue(outcome is MutationOutcome.Unverifiable, "got $outcome")
            assertTrue(outcome.newSecrets.isEmpty(), "${outcome.newSecrets}")
        }
    }

    // ---- minting to a key ----

    private val invoice = """{"pr":"lnbc210n1pjqrstuvwxyz","disposable":false,"lnurlcash":{"credit":21000}}"""

    private fun CannedService.payRequest() = PayRequest(
        callback = "$url/p/cb", minSendableMsat = 1_000, maxSendableMsat = 100_000,
        metadata = "[]", withdrawLink = "$url/w", mintPubkey = mintPubkey,
        mintFee = MintFee(0, 0), commentAllowed = 64, mintToHash = false,
        namesMintOutput = true, isLightningAddress = false,
    )

    @Test
    fun `a cp1 mints through the comment alone`() {
        val cp1 = notes[0].str("cp1")
        CannedService(invoice).use { service ->
            runBlocking { LnurlcashClient().requestMintInvoiceWithHash(service.payRequest(), 21_000, cp1) }
            assertEquals(cp1, service.param("comment"))
            assertNull(service.param("h"), "h is a hash-only extension")
            assertEquals("21000", service.param("amount"))
        }
        // one spelling of it, whatever the caller was handed
        CannedService(invoice).use { service ->
            runBlocking {
                LnurlcashClient().requestMintInvoiceWithHash(service.payRequest(), 21_000, cp1.uppercase())
            }
            assertEquals(cp1, service.param("comment"))
        }
    }

    @Test
    fun `a hash mints through the comment and compatibility parameter`() {
        val hash = hashK1(k1)
        CannedService(invoice).use { service ->
            runBlocking { LnurlcashClient().requestMintInvoiceWithHash(service.payRequest(), 21_000, hash) }
            assertEquals(hash, service.param("comment"))
            assertEquals(hash, service.param("h"))
        }
    }

    @Test
    fun `nothing else is asked for an invoice`() {
        val mintSignature = part2.array("certificates")[0].jsonObject.str("signature")
        for (bad in listOf(notes[0].str("ck1"), encodeCs1WithAmount(21_000, mintSignature, 1_800_000_000u), "not-a-32-byte-hash")) {
            CannedService(invoice).use { service ->
                assertFailsWith<LnurlcashException.RequestRefused>(bad) {
                    runBlocking { LnurlcashClient().requestMintInvoiceWithHash(service.payRequest(), 21_000, bad) }
                }
                assertEquals(0, service.requests.size, "$bad: nothing may be sent")
            }
        }
    }

    // ---- ids, lookups and note URLs ----

    @Test
    fun `a Part 1 secret is filed under its output key and looked up by its hash`() {
        // a bearer note is the one-leaf hashlock under the NUMS key: its id is that key's
        // hex(Q), and its hash is only the short form a lookup may name it by
        assertEquals(bearerNote(hashK1(k1)).outputKey, noteIdOf(k1))
        assertNotEquals(hashK1(k1), noteIdOf(k1))
        assertEquals(hashK1(k1), noteLookupOf(k1))
    }

    @Test
    fun `nothing else has a note id`() {
        val ck1 = notes[0].str("ck1")
        val corrupted = ck1.dropLast(1) + if (ck1.last() == 'q') 'p' else 'q'
        val cs1Shaped = part2.array("certificates")[0].jsonObject.str("cs1")
        for (bad in listOf("", "zz", "11".repeat(31), notes[0].str("cp1"), cs1Shaped, corrupted)) {
            assertNull(noteIdOf(bad), bad)
            assertNull(noteLookupOf(bad), bad)
        }
    }

    @Test
    fun `a note is looked up by p, a bearer note by its hash`() {
        val cp1 = notes[0].str("cp1")
        val byKey = buildNoteInfoUrlByHash("https://mint.example/w?k1=ab&amount=1", cp1)!!
        assertEquals(cp1, byKey.param("p"))
        assertEquals(null to null, byKey.param("h") to byKey.param("k1"))
        // noteLookupOf is what a caller holding only the ck1 passes in
        assertEquals(
            buildNoteInfoUrlByHash("https://mint.example/w", cp1),
            buildNoteInfoUrlByHash("https://mint.example/w", noteLookupOf(notes[0].str("ck1"))!!),
        )

        val hash = hashK1(k1)
        val byHash = buildNoteInfoUrlByHash("https://mint.example/w", hash)!!
        // every lookup is p now; h is no longer sent
        assertEquals(hash, byHash.param("p"))
        assertNull(byHash.param("h"))

        // the value that spends the note is never a lookup
        assertNull(buildNoteInfoUrlByHash("https://mint.example/w", notes[0].str("ck1")))
    }

    @Test
    fun `a note URL may carry a ck1 but never a cp1`() {
        val url = "https://mint.example/w?k1=${notes[0].str("ck1")}&amount=21000"
        assertEquals(url, resolveNoteInput(url))
        assertEquals(notes[0].str("ck1"), noteK1(url))
        assertNull(resolveNoteInput("https://mint.example/w?k1=${notes[0].str("cp1")}&amount=21000"))
    }
}
