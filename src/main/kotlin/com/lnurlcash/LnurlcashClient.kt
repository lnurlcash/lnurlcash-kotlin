package com.lnurlcash

import java.io.IOException
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import uniffi.lnurlcash_core.FfiPolicy
import uniffi.lnurlcash_core.FfiMethod
import uniffi.lnurlcash_core.FfiMeltState
import uniffi.lnurlcash_core.FfiSpendVerdict
import uniffi.lnurlcash_core.checkSpend
import uniffi.lnurlcash_core.FfiRequest
import uniffi.lnurlcash_core.LnurlcashException
import uniffi.lnurlcash_core.invoiceRequest
import uniffi.lnurlcash_core.mintInvoiceRequest
import uniffi.lnurlcash_core.mintInvoiceRequestWithHash
import uniffi.lnurlcash_core.meltRequest
import uniffi.lnurlcash_core.mergeRequest
import uniffi.lnurlcash_core.mergeRequestWithHash
import uniffi.lnurlcash_core.mintAddressRequest
import uniffi.lnurlcash_core.noteInfoRequest
import uniffi.lnurlcash_core.parseInvoice
import uniffi.lnurlcash_core.parseMintAddress
import uniffi.lnurlcash_core.FfiMutationKind
import uniffi.lnurlcash_core.parseMutation
import uniffi.lnurlcash_core.parseNoteInfoByHash
import uniffi.lnurlcash_core.parseMintInvoice
import uniffi.lnurlcash_core.mintCredit
import uniffi.lnurlcash_core.parseMeltVerify
import uniffi.lnurlcash_core.parsePayRequest
import uniffi.lnurlcash_core.parseVerify
import uniffi.lnurlcash_core.payRequestRequest
import uniffi.lnurlcash_core.rotateRequest
import uniffi.lnurlcash_core.rotateRequestWithHash
import uniffi.lnurlcash_core.splitRequest
import uniffi.lnurlcash_core.splitRequestWithHash
import uniffi.lnurlcash_core.verifyRequest

/**
 * An LNURLcash client.
 *
 * Everything about the protocol - what to request, what a response means, which
 * secrets must survive a failure - lives in the Rust core. This class performs
 * the HTTP exchange and shapes the result into Kotlin types.
 *
 * Mutating operations return [MutationOutcome] rather than throwing. That is
 * the point of this wrapper: the dangerous case is not an error but an
 * *unknown*, and a `catch` block invites treating "the answer was lost" as "it
 * did not happen".
 *
 * @param http the HTTP client to use. Supply your own to configure proxies,
 *   Tor, or connection pooling - but see the note on retries below, which is
 *   not optional.
 * @param timeout bounded wait. Without one a hung service blocks forever.
 * @param offline refuse to make any request at all. For a caller that wants
 *   certainty nothing reaches the network, rather than trusting that it
 *   happens not to.
 * @param secretSource where replacement note secrets come from. Substitute for
 *   a hardware RNG - and note that a predictable secret is a note anyone can
 *   spend.
 * @param requireSignatures require a timed certificate for every swap output.
 *   A key output requires one even if this is false.
 * @param requireMintPubkey require the service to publish its signing key.
 * @param mutationRetries how many times to re-send an identical request when
 *   its outcome is unknown. Zero gives up after the first ambiguous answer.
 */
public class LnurlcashClient(
    private val timeout: Duration = Duration.ofSeconds(30),
    http: OkHttpClient = defaultHttpClient(timeout),
    private val offline: Boolean = false,
    private val secretSource: () -> String = ::generateNoteSecret,
    private val requireSignatures: Boolean = true,
    private val requireMintPubkey: Boolean = true,
    private val mutationRetries: Int = 1,
) {

    /**
     * The two options as the core reads them, built once. Every parse goes
     * through this rather than a loose boolean, so the two cannot be crossed
     * at a call site: the core used to hang the `mintPubkey` check off the
     * signatures flag, and they are unrelated questions.
     */
    private val policy: FfiPolicy = FfiPolicy(
        requireSignatures = requireSignatures,
        requireMintPubkey = requireMintPubkey,
    )

    private val transport = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    public companion object {
        /**
         * HTTP retries and redirects are disabled. The library retries
         * identical mutations explicitly and never forwards bearer material
         * to a redirect destination.
         */
        public fun defaultHttpClient(timeout: Duration): OkHttpClient =
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .readTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .callTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .build()
    }

    /** Look up a note by its public reference, keeping the spend local. */
    public suspend fun fetchNoteInfo(url: String): NoteInfo {
        val k1 = noteK1(url) ?: throw LnurlcashException.RequestRefused("missing note spend")
        val spend = checkSpend(k1, url)
        if (spend == null || spend.verdict is FfiSpendVerdict.Fails) {
            throw LnurlcashException.RequestRefused("the spend does not open this note")
        }
        val reference = noteLookupOf(k1)
            ?: throw LnurlcashException.RequestRefused("invalid note spend")
        val lookup = buildNoteInfoUrlByHash(url, reference)
            ?: throw LnurlcashException.RequestRefused("invalid note URL")
        val info = parseNoteInfoByHash(send(noteInfoRequest(lookup)), policy)
        return NoteInfo(
            callback = info.callback,
            k1 = k1,
            maxWithdrawableMsat = info.maxWithdrawable.toLong(),
            minWithdrawableMsat = info.minWithdrawable.toLong(),
            defaultDescription = info.defaultDescription,
            mintPubkey = info.mintPubkey,
            fees = info.fees.toKotlin(),
            payLink = info.payLink,
            signature = info.signature,
        )
    }

    /**
     * Burn [k1] and receive a fresh secret of the same value, which the service
     * never sees: this wallet generates it and discloses only its hash.
     *
     * Closes the window in which any previous holder - or a logged URL, or the
     * service that generated the original preimage - could still redeem the note.
     */
    public suspend fun rotate(callback: String, k1: String): MutationOutcome<RotatedNote> {
        val fresh = secretSource()
        return mutate({ rotateRequest(callback, k1, fresh) }, FfiMutationKind.ROTATE) { response ->
            RotatedNote(k1 = fresh, signature = response.signature)
        }
    }

    /**
     * Burn one or many notes; mint one worth [amountMsat] and one carrying the
     * remainder. Splitting several at once needs no prior merge.
     */
    public suspend fun split(
        callback: String,
        k1s: List<String>,
        amountMsat: Long,
    ): MutationOutcome<SplitNotes> {
        val fresh = secretSource()
        val change = secretSource()
        return mutate(
            { splitRequest(callback, k1s, amountMsat.toULong(), fresh, change) },
            FfiMutationKind.SPLIT,
        ) { response ->
            SplitNotes(
                k1 = fresh,
                change = change,
                signature = response.signature,
                changeSignature = response.changeSignature,
            )
        }
    }

    /** Burn all the given notes; mint one worth their sum. */
    public suspend fun merge(callback: String, k1s: List<String>): MutationOutcome<RotatedNote> {
        val fresh = secretSource()
        return mutate({ mergeRequest(callback, k1s, fresh) }, FfiMutationKind.MERGE) { response ->
            RotatedNote(k1 = fresh, signature = response.signature)
        }
    }

    // ---- into outputs the caller already holds ----
    //
    // The same three mutations, naming the output rather than generating it.
    // This is how a note moves to a Part 2 key, and what a hardware wallet
    // drives: its own RNG or key tree produces the output, and whatever stands
    // behind it never enters this process.
    //
    // That is also the catch. This library never saw the secret, so nothing
    // here can hand it back: MutationOutcome.Unknown and Unverifiable carry no
    // secrets from these. Persist the key or secret behind every output BEFORE
    // calling, exactly as the generating variants do for you.
    //
    // An output is a hash, sent as `h` (`h2` for a split's change), or a Part 2
    // `cp1`, sent as `p1` (`p2`). LUD-25 renamed the parameters; a hash keeps
    // the old names, which every mint that ever took one accepts, and a key
    // goes under the new ones, which only a Part 2 mint takes anyway. Decided
    // per value, never by a version flag, the same rule lnurl-wallet follows.
    // An input k1 may be a Part 1 secret or a Part 2 `ck1`; the service tells
    // them apart by shape.

    /**
     * Burn [k1] and mint a note of the same value to [h]: a hash, or a Part 2
     * `cp1`. Persist whatever stands behind [h] before calling.
     */
    public suspend fun rotateWithHash(callback: String, k1: String, h: String): MutationOutcome<HashedNote> =
        mutate({ rotateRequestWithHash(callback, k1, h) }, FfiMutationKind.ROTATE) { response ->
            HashedNote(signature = response.signature)
        }

    /**
     * Burn one or many notes; mint one worth [amountMsat] to [h] and one
     * carrying the remainder to [h2]. Each output is a hash or a Part 2 `cp1`,
     * independently. Persist what stands behind both before calling.
     */
    public suspend fun splitWithHash(
        callback: String,
        k1s: List<String>,
        amountMsat: Long,
        h: String,
        h2: String,
    ): MutationOutcome<HashedSplitNotes> =
        mutate(
            { splitRequestWithHash(callback, k1s, amountMsat.toULong(), h, h2) },
            FfiMutationKind.SPLIT,
        ) { response ->
            HashedSplitNotes(signature = response.signature, changeSignature = response.changeSignature)
        }

    /**
     * Burn all the given notes, of either kind; mint one worth their sum to
     * [h]. Persist whatever stands behind [h] before calling.
     */
    public suspend fun mergeWithHash(callback: String, k1s: List<String>, h: String): MutationOutcome<HashedNote> =
        mutate({ mergeRequestWithHash(callback, k1s, h) }, FfiMutationKind.MERGE) { response ->
            HashedNote(signature = response.signature)
        }

    /**
     * Burn a note; the service pays [invoice] of exactly its value. Merge
     * several notes first to melt them together.
     *
     * A [MutationOutcome.Confirmed] here means the payment is IN FLIGHT, not
     * that the note is spent - see [MeltReceipt].
     */
    public suspend fun melt(
        callback: String,
        k1: String,
        invoice: String,
    ): MutationOutcome<MeltReceipt> =
        mutate({ meltRequest(callback, k1, invoice) }, FfiMutationKind.MELT) { response ->
            MeltReceipt(invoice = response.pr, verifyUrl = response.verify)
        }

    /**
     * After a [MutationOutcome.Unknown]: did the burn actually happen?
     *
     * Probe one of the inputs. [NoteFate.LIVE] means the request never landed
     * and the preserved secrets minted nothing; [NoteFate.GONE] means the burn
     * landed and those secrets are the only money left; [NoteFate.UNKNOWN]
     * means keep everything and try again later.
     */
    public suspend fun probeBurnedNote(url: String): NoteFate = try {
        if (fetchNoteInfo(url).maxWithdrawableMsat > 0) NoteFate.LIVE else NoteFate.GONE
    } catch (err: LnurlcashException.NoteSpent) {
        NoteFate.GONE
    } catch (err: LnurlcashException.NoteUnknown) {
        NoteFate.GONE
    } catch (err: Throwable) {
        NoteFate.UNKNOWN
    }

    /**
     * Resolve what a split's change or a merge's output is actually worth, then
     * rotate it.
     *
     * Read the authoritative value using a public note reference, then
     * move it to a fresh secret.
     */
    public suspend fun settleNote(
        baseUrl: String,
        k1: String,
        expectedAmountMsat: Long,
        signature: String? = null,
    ): SettledNote {
        val url = withNewK1(baseUrl, k1, expectedAmountMsat, signature)
            ?: throw LnurlcashException.RequestRefused("that note URL does not parse")
        val info = fetchNoteInfo(url)
        if (info.maxWithdrawableMsat == 0L) {
            throw LnurlcashException.Protocol("the note is pending or burned")
        }
        return when (val rotated = rotate(info.callback, k1)) {
            is MutationOutcome.Confirmed -> SettledNote(
                k1 = rotated.value.k1,
                amountMsat = info.maxWithdrawableMsat,
                signature = rotated.value.signature,
                callback = info.callback,
            )
            // Definitive: the service refused and burned nothing, so the
            // original k1 and its signature still identify the note. This is the
            // only outcome the best-effort fallback may cover.
            is MutationOutcome.Rejected -> SettledNote(
                k1 = k1,
                amountMsat = info.maxWithdrawableMsat,
                signature = signature,
                callback = info.callback,
            )
            // Unknown MAY have applied; Unverifiable definitely DID. Either
            // way the rotated note exists, or might, at the hash the wallet
            // disclosed, and newSecrets is the only key to it. These used to
            // fall into an `else` beside Rejected and return the old k1 --
            // handing back a secret the service had burned while dropping the
            // live one, which loses the note outright.
            is MutationOutcome.Unknown -> throw LnurlcashException.Ambiguous(
                rotated.message,
                rotated.newSecrets,
            )
            is MutationOutcome.Unverifiable -> throw LnurlcashException.Unverifiable(
                rotated.message,
                rotated.newSecrets,
            )
        }
    }

    public suspend fun fetchPayRequest(url: String): PayRequest {
        val info = parsePayRequest(send(payRequestRequest(url)))
        return PayRequest(
            callback = info.callback,
            minSendableMsat = info.minSendable.toLong(),
            maxSendableMsat = info.maxSendable.toLong(),
            metadata = info.metadata,
            withdrawLink = info.withdrawLink,
            mintPubkey = info.mintPubkey,
            mintFee = info.mintFee?.toKotlin(),
            commentAllowed = info.commentAllowed?.toLong(),
            mintToHash = info.mintToHash,
            namesMintOutput = info.namesMintOutput,
            isLightningAddress = info.isLightningAddress,
        )
    }

    /** A plain LUD-06 invoice. Mints nothing: it names no output. */
    public suspend fun requestInvoice(payCallback: String, amountMsat: Long): Invoice {
        val body = send(invoiceRequest(payCallback, amountMsat.toULong()))
        val invoice = parseInvoice(body, amountMsat.toULong())
        return Invoice(
            invoice = invoice.pr,
            verifyUrl = invoice.verify,
            disposable = invoice.disposable,
        )
    }

    /** Request a mint invoice for a secret the caller has already persisted. */
    public suspend fun requestMintInvoice(
        payRequest: PayRequest,
        amountMsat: Long,
        mintSecret: String,
    ): Invoice = requestMintQuote(payRequest, amountMsat) {
        mintInvoiceRequest(payRequest.callback, amountMsat.toULong(), mintSecret)
    }

    /** Request a mint invoice for a known bearer hash or cp1 output key. */
    public suspend fun requestMintInvoiceWithHash(
        payRequest: PayRequest,
        amountMsat: Long,
        h: String,
    ): Invoice = requestMintQuote(payRequest, amountMsat) {
        mintInvoiceRequestWithHash(payRequest.callback, amountMsat.toULong(), h)
    }

    private suspend fun requestMintQuote(
        payRequest: PayRequest,
        amountMsat: Long,
        buildRequest: () -> FfiRequest,
    ): Invoice {
        val fee = payRequest.mintFee?.toFfi()
        if (!payRequest.namesMintOutput || fee == null) {
            throw LnurlcashException.RequestRefused("the payRequest does not mint notes")
        }
        if (amountMsat !in payRequest.minSendableMsat..payRequest.maxSendableMsat ||
            amountMsat <= 0 || mintCredit(amountMsat.toULong(), fee) == null
        ) {
            throw LnurlcashException.RequestRefused("the requested amount cannot mint a note")
        }
        val invoice = parseMintInvoice(send(buildRequest()), amountMsat.toULong(), fee)
        return Invoice(invoice.pr, invoice.verify, invoice.disposable, invoice.creditMsat?.toLong())
    }

    public suspend fun fetchMeltStatus(verifyUrl: String): MeltStatus =
        when (val result = parseMeltVerify(send(verifyRequest(verifyUrl)))) {
            FfiMeltState.InFlight -> MeltStatus.InFlight
            is FfiMeltState.Settled -> MeltStatus.Settled(result.preimage)
            FfiMeltState.Failed -> MeltStatus.Failed
        }

    /**
     * LUD-21: has this invoice settled?
     *
     * Safe to call and safe to disclose. Minting is comment-bound, so the
     * preimage a settled invoice reveals is settlement proof and never the
     * note's credential.
     */
    public suspend fun fetchInvoiceStatus(verifyUrl: String): InvoiceStatus {
        val result = parseVerify(send(verifyRequest(verifyUrl)))
        return InvoiceStatus(
            settled = result.settled,
            preimage = result.preimage,
            invoice = result.pr,
        )
    }

    /** Best-effort discovery. Experimental and optional; most services lack it. */
    public suspend fun fetchMintAddress(url: String): MintAddress {
        val info = parseMintAddress(send(mintAddressRequest(url)))
        return MintAddress(
            callback = info.callback,
            payLink = info.payLink,
            maxWithdrawableMsat = info.maxWithdrawable.toLong(),
            minWithdrawableMsat = info.minWithdrawable.toLong(),
            nodePubkey = info.nodePubkey,
            nodeAlias = info.nodeAlias,
            nodeUri = info.nodeUri,
            nodeColor = info.nodeColor,
            nodeCapacityMsat = info.nodeCapacityMsat?.toLong(),
            nodeNumChannels = info.nodeNumChannels?.toLong(),
            nodeNumPeers = info.nodeNumPeers?.toLong(),
            nodeUris = info.nodeUris,
            sunsetDate = info.sunsetDate,
            outstandingNotesMsat = info.outstandingNotesMsat?.toLong(),
        )
    }

    // ---- the plumbing ----

    private suspend fun send(request: FfiRequest): String {
        if (offline) {
            throw LnurlcashException.RequestRefused("offline mode is on - no request was made")
        }
        if (!isAllowedServiceUrl(request.url)) {
            throw LnurlcashException.RequestRefused(
                "refusing to fetch that URL - only https, or http to a loopback or .onion host, is allowed",
            )
        }
        val builder = Request.Builder().url(request.url)
        when (request.method) {
            FfiMethod.GET -> builder.get()
            FfiMethod.POST -> builder.post(
                requireNotNull(request.body).toRequestBody("application/x-www-form-urlencoded".toMediaType()),
            )
        }
        val call = transport.newCall(builder.build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { continuation.resume(it.body?.string() ?: "") }
                }
            })
        }
    }

    /**
     * Perform a mutation and classify what happened.
     *
     * Every failure between here and a parsed answer is an unknown outcome
     * carrying the fresh secrets - including a refused connection, which may
     * still have been refused *after* the service processed the request.
     */
    private suspend fun <T> mutate(
        buildRequest: () -> FfiRequest,
        kind: FfiMutationKind,
        onConfirmed: (uniffi.lnurlcash_core.FfiMutation) -> T,
    ): MutationOutcome<T> {
        // Building can refuse - a callback URL this library will not fetch, a
        // mutation naming no note. That is a definitive "nothing was sent", and
        // it belongs in the outcome rather than thrown past it: a caller
        // matching on MutationOutcome should not also need a try/catch.
        val request = try {
            buildRequest()
        } catch (err: LnurlcashException) {
            return MutationOutcome.Rejected(err)
        }
        // Reuse the exact request and its secrets for any retry.
        val attempts = mutationRetries.coerceAtLeast(0)
        var lost: MutationOutcome.Unknown? = null
        for (attempt in 0..attempts) {
            when (val outcome = attemptMutation(request, kind, onConfirmed)) {
                is MutationOutcome.Unknown -> lost = outcome
                is MutationOutcome.Rejected -> return lost ?: outcome
                else -> return outcome
            }
        }
        return lost!!
    }

    private suspend fun <T> attemptMutation(
        request: FfiRequest,
        kind: FfiMutationKind,
        onConfirmed: (uniffi.lnurlcash_core.FfiMutation) -> T,
    ): MutationOutcome<T> {
        val body = try {
            send(request)
        } catch (err: LnurlcashException.RequestRefused) {
            // nothing left the process - the note is untouched
            return MutationOutcome.Rejected(err)
        } catch (err: Throwable) {
            return MutationOutcome.Unknown(
                newSecrets = request.newSecrets,
                message = "the service could not be reached, or its answer was lost - " +
                    "the mutation may still have been applied",
                cause = err,
            )
        }
        return try {
            // request.outputs is what tells the core a cp1 output from a hash,
            // and so which one is owed a certificate. An output missing from it
            // is read as a hash, which would quietly drop the cp1 check - so it
            // is always the request's own list, never a restatement of it.
            MutationOutcome.Confirmed(
                onConfirmed(parseMutation(body, request.newSecrets, kind, request.outputs, policy)),
            )
        } catch (err: LnurlcashException.Ambiguous) {
            MutationOutcome.Unknown(
                newSecrets = err.newSecrets,
                message = err.detail,
                cause = err,
            )
        } catch (err: LnurlcashException.Unverifiable) {
            // NOT a rejection: the mutation landed, and the note it minted is
            // real. Its own outcome, carrying the only key to that value.
            MutationOutcome.Unverifiable(
                newSecrets = err.newSecrets,
                message = err.detail,
            )
        } catch (err: LnurlcashException) {
            MutationOutcome.Rejected(err)
        }
    }
}
