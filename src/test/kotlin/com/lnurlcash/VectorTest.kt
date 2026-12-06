package com.lnurlcash

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import uniffi.lnurlcash_core.mintInvoiceRequest
import uniffi.lnurlcash_core.mintInvoiceRequestWithHash
import uniffi.lnurlcash_core.parseMintInvoice
import uniffi.lnurlcash_core.parsePayRequest
import uniffi.lnurlcash_core.parseVerify

/**
 * Every assertion here comes from lnurlcash-conformance, the same files the
 * TypeScript, Python, Rust and Go implementations are held to. A disagreement
 * means one of the two is wrong, which is the entire point of keeping them
 * separate.
 */
class VectorTest {

    @BeforeTest
    fun requireVectors() {
        assertTrue(
            Vectors.available,
            "conformance vectors not found at ${Vectors.directory} - " +
                "check out lnurlcash-conformance alongside this repo, or set LNURLCASH_CONFORMANCE",
        )
    }

    @Test
    fun `url admission vectors`() {
        for (url in Vectors.load("url-admission.json").array("allowed")) {
            assertTrue(isAllowedServiceUrl(url.jsonPrimitive.content), "should allow $url")
        }
        for (case in Vectors.cases("url-admission.json", "rejected")) {
            assertTrue(
                !isAllowedServiceUrl(case.str("url")),
                "should reject ${case.str("url")} - ${case.str("why")}",
            )
        }
    }

    @Test
    fun `input resolution vectors`() {
        for (case in Vectors.cases("input-resolution.json", "lnurl")) {
            assertEquals(case.strOrNull("expect"), resolveLnurlInput(case.str("input")))
        }
        for (case in Vectors.cases("input-resolution.json", "mint")) {
            assertEquals(case.strOrNull("expect"), resolveMintInput(case.str("input")))
        }
        for (case in Vectors.cases("input-resolution.json", "note")) {
            assertEquals(case.strOrNull("expect"), resolveNoteInput(case.str("input")))
        }
        for (case in Vectors.cases("input-resolution.json", "mintAddressUrl")) {
            assertEquals(case.strOrNull("expect"), mintAddressUrl(case.str("payUrl")))
        }
    }

    @Test
    fun `note url vectors`() {
        for (case in Vectors.cases("note-url.json", "parse")) {
            val url = case.str("url")
            assertEquals(case.strOrNull("k1"), noteK1(url), "k1 of $url")
            assertEquals(
                case.longOrNull("declaredAmountMsat"),
                noteDeclaredAmountMsat(url),
                "declared amount of $url",
            )
            assertEquals(case.strOrNull("signature"), noteSignature(url), "signature of $url")
        }
        for (case in Vectors.cases("note-url.json", "build")) {
            assertEquals(
                case.str("expect"),
                buildNoteUrl(case.str("withdrawLink"), case.str("k1"), case.longOrNull("amountMsat")),
            )
        }
        for (case in Vectors.cases("note-url.json", "withNewK1")) {
            assertEquals(
                case.str("expect"),
                withNewK1(
                    case.str("url"),
                    case.str("k1"),
                    case.long("amountMsat"),
                    case.strOrNull("signature"),
                ),
            )
        }
        for (case in Vectors.cases("note-url.json", "withoutK1")) {
            assertEquals(
                case.str("expect"),
                withoutK1(case.str("url"), case.long("amountMsat"), case.strOrNull("signature")),
            )
        }
    }

    @Test
    fun `fee vectors`() {
        for (case in Vectors.cases("fees.json", "parse")) {
            val parsed = parseFees(case.toString())
            if (case["expect"] is JsonNull || case["expect"] == null) {
                assertNull(parsed, case.toString())
            } else {
                assertEquals(case["expect"]!!.mintFee(), parsed, case.toString())
            }
        }
        for (case in Vectors.cases("fees.json", "apply")) {
            val net = applyMintFee(
                case.long("grossMsat"),
                case["fee"]?.takeIf { it !is JsonNull }?.mintFee() ?: MintFee(0, 0),
            )
            val expected = case.longOrNull("expect")
            if (expected == null) {
                assertEquals("insufficient value", case.str("error"))
                assertTrue(net < 1_000, case.toString())
            } else {
                assertEquals(expected, net, case.toString())
            }
        }
        for (case in Vectors.cases("fees.json", "grossUp")) {
            assertEquals(
                case.long("expect"),
                grossUpForMintFee(case.long("netMsat"), case["fee"]?.takeIf { it !is JsonNull }?.mintFee() ?: MintFee(0, 0)),
                "gross up ${case.long("netMsat")}",
            )
        }
    }

    @Test
    fun `gross up is always the true minimum`() {
        val spec = Vectors.load("fees.json").obj("grossUpRoundTrip")
        for (rawFee in spec.array("fees")) {
            val fee = rawFee.mintFee()
            for (rawNet in spec.array("netAmountsMsat")) {
                val net = rawNet.jsonPrimitive.content.toLong()
                val gross = grossUpForMintFee(net, fee)
                assertEquals(net, applyMintFee(gross, fee), "$net through $fee")
                assertTrue(applyMintFee(gross - 1, fee) < net, "$net through $fee: not minimal")
            }
        }
    }

    @Test
    fun `bolt11 vectors`() {
        for (case in Vectors.cases("bolt11.json", "decodeAmountMsat")) {
            assertEquals(
                case.longOrNull("expect"),
                decodeBolt11AmountMsat(case.str("pr")),
                "amount of ${case.str("pr")}",
            )
        }
        for (case in Vectors.cases("bolt11.json", "isInvoice")) {
            assertEquals(
                case.bool("expect"),
                isBolt11Invoice(case.str("pr")),
                "shape of ${case.str("pr")}",
            )
        }
        for (case in Vectors.cases("bolt11.json", "sameInvoice")) {
            assertEquals(case.bool("expect"), sameInvoice(case.str("a"), case.str("b")))
        }
        for (case in Vectors.cases("bolt11.json", "isPreimage")) {
            assertEquals(
                case.bool("expect"),
                isPreimage(case.str("value")),
                "preimage shape of ${case.str("value")}",
            )
        }
    }

    @Test
    fun `amounts survive the crossing as Long`() {
        // the bindings speak ULong; this wrapper speaks Long. 21M BTC in msat is
        // the largest amount that can exist, and it must round-trip exactly.
        val allBitcoin = 2_100_000_000_000_000L
        val fee = MintFee(baseFeeMsat = 3, feePpm = 999_999)
        assertEquals(2_099_999_997L, applyMintFee(allBitcoin, fee))
        assertEquals(3_000_001L, grossUpForMintFee(1, fee))
    }

    /**
     * LUD-25 minting, from pay-request.json.
     *
     * This is the suite that would have caught the library sitting on the
     * deleted preimage-keyed model for a month: nothing here states an opinion
     * of its own, so a draft change lands as a red test rather than as a silent
     * divergence discovered by a wallet that could not mint.
     */
    @Test
    fun `pay request vectors`() {
        val vectors = Vectors.load("pay-request.json")

        for (case in vectors.array("accepted").map { it.jsonObject }) {
            val name = case.str("name")
            val info = parsePayRequest(case.obj("body").toString())
            assertEquals(case.strOrNull("withdrawLink"), info.withdrawLink, name)
            assertEquals(case.longOrNull("commentAllowed"), info.commentAllowed?.toLong(), name)
            val expectedFee = case["mintFee"]?.takeIf { it !is JsonNull }?.mintFee()
            assertEquals(expectedFee?.baseFeeMsat, info.mintFee?.baseFeeMsat?.toLong(), name)
            assertEquals(expectedFee?.feePpm, info.mintFee?.feePpm?.toLong(), name)
            // A payRequest is only a mint if it can carry the commitment, and a
            // mint is only a mint if it advertises where the note will live.
            assertEquals(info.withdrawLink != null && info.commentAllowed != null, info.namesMintOutput, name)
        }

        for (case in vectors.array("rejected").map { it.jsonObject }) {
            val name = case.str("name")
            assertTrue(
                runCatching { parsePayRequest(case.obj("body").toString()) }.isFailure,
                "$name: must not parse",
            )
        }

        // The mint callback names the note before the invoice exists.
        val callback = "https://mint.example/p/cb"
        val mintCallback = vectors.obj("mintCallback")
        for (case in mintCallback.array("accepted").map { it.jsonObject }) {
            val name = case.str("name")
            val comment = case.str("comment")
            val amount = case.long("amountMsat")
            val request = mintInvoiceRequestWithHash(callback, amount.toULong(), comment)
            // LUD-25 carries the commitment as a mandatory LUD-12 comment; h
            // repeats it for the additive ForgeSworn profile.
            assertTrue(request.url.contains("comment=$comment"), "$name: ${request.url}")
            assertEquals(isPreimage(comment), request.url.contains("h=$comment"), name)
            assertTrue(request.url.contains("amount=$amount"), name)
            case.strOrNull("noteId")?.let { assertEquals(comment, it, name) }
            if ("paymentPreimageIsBearerK1" in case) {
                assertEquals(false, case.bool("paymentPreimageIsBearerK1"), name)
            }
        }
        for (case in mintCallback.array("rejected").map { it.jsonObject }) {
            val name = case.str("name")
            val amount = case.long("amountMsat")
            val comment = case.strOrNull("comment")
            // A null comment is the unnamed mint the draft forbids: this
            // library cannot express one, because the minting builder requires
            // the commitment. A malformed one is refused before it is sent.
            if (name != "missing comment" && name != "malformed comment") continue
            val attempt = runCatching {
                if (comment == null) {
                    mintInvoiceRequest(callback, amount.toULong(), "")
                } else {
                    mintInvoiceRequestWithHash(callback, amount.toULong(), comment)
                }
            }
            assertTrue(attempt.isFailure, "$name: must be refused before anything is sent")
        }

        val invoice = vectors.obj("invoice")
        val quotedFees = invoice.obj("fees")
        val fees = MintFee(quotedFees.long("base_msat"), quotedFees.long("ppm")).toFfi()
        for (case in invoice.array("accepted").map { it.jsonObject }) {
            val name = case.str("name")
            val parsed = parseMintInvoice(case.obj("body").toString(), case.long("requestedMsat").toULong(), fees)
            assertEquals(case.long("credit").toULong(), parsed.creditMsat, name)
            assertEquals(case.bool("disposable"), parsed.disposable, name)
            assertEquals(case.strOrNull("verify"), parsed.verify, name)
        }
        for (case in invoice.array("rejected").map { it.jsonObject }) {
            val name = case.str("name")
            assertTrue(
                runCatching {
                    parseMintInvoice(case.obj("body").toString(), case.long("requestedMsat").toULong(), fees)
                }.isFailure,
                "$name: must not parse",
            )
        }

        val verify = vectors.obj("verify")
        for (case in verify.array("accepted").map { it.jsonObject }) {
            val name = case.str("name")
            val parsed = parseVerify(case.obj("body").toString())
            assertEquals(case.bool("settled"), parsed.settled, name)
            assertEquals(case.strOrNull("preimage"), parsed.preimage, name)
        }
        for (case in verify.array("rejected").map { it.jsonObject }) {
            val name = case.str("name")
            assertTrue(
                runCatching { parseVerify(case.obj("body").toString()) }.isFailure,
                "$name: must not parse",
            )
        }
    }
}

/**
 * The derivation vectors, driven through the Kotlin facade rather than the
 * Rust directly. The core already grades itself against these files; what this
 * adds is the FFI boundary, where every value crosses as hex and a marshalling
 * mistake would be invisible from either side alone.
 */
class DerivationVectorTest {
    @Test
    fun `derives the m139' branch node - Part 2's address branch, no separate purpose`() {
        for (case in Vectors.cases("cash-derivation.json", "cases")) {
            val name = case["name"]!!.jsonPrimitive.content
            val host = case["host"]!!.jsonPrimitive.content
            val root = deriveCashRoot(case["seedHex"]!!.jsonPrimitive.content)
            assertEquals(case["cashRoot"]!!.jsonPrimitive.content, root, name)

            val domainNode = deriveCashDomainNode(root, host)
            assertEquals(case["domainNode"]!!.jsonPrimitive.content, domainNode, name)
        }
    }

    @Test
    fun `derives a legacy HMAC note from the pre-timestamp fixture`() {
        val root = deriveNoteRoot("5eb00bbddcf069084889a8ab9155568165f5c453ccb85e70811aaed6f6da5fc19a5ac40b389cd370d086206dec8aa6c43daea6690f20ad3d8d48b2d2ce9e38e4")
        assertEquals("1f6016c80339b45dfdd1b3877c1a97d74b063cad54c4ccb866be39ed25ee2ab0", deriveNoteSecret(root, "mint.example", 0u))
    }

    @Test
    fun `builds the private lookup a restore walk needs`() {
        val h = "ab".repeat(32)
        assertEquals(
            // every lookup is p now, a bearer note's hash included
            "https://mint.example/w?p=$h",
            buildNoteInfoUrlByHash("https://mint.example/w?k1=aa&amount=1", h),
        )
        assertNull(buildNoteInfoUrlByHash("https://mint.example/w", "not-a-hash"))
    }
}
