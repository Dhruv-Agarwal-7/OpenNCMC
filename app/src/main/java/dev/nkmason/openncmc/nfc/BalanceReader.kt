package dev.nkmason.openncmc.nfc

import android.nfc.tech.IsoDep
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Best-effort EMV balance reader.
 *
 * Flow mirrors the captured pm3 trace: SELECT PPSE -> SELECT AID ->
 * GET PROCESSING OPTIONS -> parse AFL -> READ RECORDS -> look for balance
 * TLV tags (9F79 available offline balance, 9F08, 9F5F). All transceives are
 * logged through [handler].
 *
 * This is a scaffold; specific RuPay prepaid quirks (proprietary DF tags,
 * SFI layout) are handled on a best-effort basis. The log screen is the
 * primary deliverable.
 */
class BalanceReader(private val handler: IsoDepHandler) {

    data class CardInfo(
        val pan: String? = null,
        val panMasked: String? = null,
        val expiryMmYy: String? = null,
        val effectiveYyyyMmDd: String? = null,
        val country: String? = null,
        val currencyCode: String? = null,
        val appLabel: String? = null,
        val appPreferredName: String? = null,
        val appVersion: String? = null,
        val serviceCode: String? = null,
        val aid: String? = null
    )

    /** Best-effort decode of a RuPay prepaid transaction-log entry (SFI 16). */
    data class TxnEntry(
        val dateYyyyMmDd: String?,
        val txnId: String?,
        val accountId: String?,
        val amountBestEffort: Long?,
        val rawHex: String
    )

    data class Result(
        val balanceMinorUnits: Long?,
        val currencyCode: String?,
        val aid: String,
        val ppseName: String,
        val recordsRead: Int,
        val card: CardInfo = CardInfo(),
        val transactions: List<TxnEntry> = emptyList()
    )

    suspend fun readBalance(isoDep: IsoDep?): Result? {
        val tag = isoDep ?: run {
            handler.error("No IsoDep connected")
            return null
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                if (!tag.isConnected) {
                    handler.info("Connecting IsoDep...")
                    tag.connect()
                    tag.timeout = 15_000
                }
                handler.info("timeout=${tag.timeout}ms hiLen=${tag.hiLayerResponse?.let(::b)} maxTransceive=${tag.maxTransceiveLength}")
                val r = executeFlow(tag)
                handler.setResult(r)
                r
            }.onFailure {
                handler.error("readBalance failed", it)
                handler.setResult(null)
            }.getOrNull()
        }
    }

    private fun b(bytes: ByteArray?): String = bytes?.toHex() ?: "null"

    private fun executeFlow(tag: IsoDep): Result? {
        // 1. SELECT PPSE 2PAY.SYS.DDF01
        val ppseResp = handler.send(
            selectApduByName("2PAY.SYS.DDF01"),
            note = "SELECT PPSE",
            explain = "Select the PPSE 2PAY.SYS.DDF01 to discover payment apps; the RuPay AID lives in tag 4F inside BF0C then 61."
        )
        if (!isSuccess(ppseResp)) {
            handler.error("PPSE select failed SW=${sw(ppseResp)}")
            return null
        }
        val aid = findTlv(ppseResp, 0x4F) ?: hexToBytes("A0000005241010")
        handler.info("AID=${aid.toHex()}")

        // 2. SELECT AID
        val aidResp = handler.send(
            selectApdu(aid),
            note = "SELECT AID",
            explain = "Select the RuPay app by AID; the FCI response holds the PDOL (9F38), log pointer (9F4D) and app label (50)."
        )
        if (!isSuccess(aidResp)) {
            handler.error("AID select failed SW=${sw(aidResp)}")
            return null
        }

        // 3. GET PROCESSING OPTIONS (fill PDOL from AID FCI tag 9F38)
        val pdol = findTlv(aidResp, 0x9F38)
        val pdolData = if (pdol != null) fillPdol(pdol) else ByteArray(0)
        handler.info("PDOL=${pdol?.toHex() ?: "none"} data=${pdolData.toHex()}")
        val gpoResp = handler.send(
            gpoApdu(pdolData),
            note = "GET PROCESSING OPTIONS",
            explain = "GPO with the filled PDOL wrapped in tag 83; card returns AIP (82) + AFL (94) listing which SFI/records to read."
        )
        if (!isSuccess(gpoResp)) {
            handler.error("GPO failed SW=${sw(gpoResp)}")
            return null
        }

        // 4. Parse AFL. GPO resp format 1 = tag 80 (AIP 2 bytes + AFL);
        // format 2 = tag 77 constructed containing tag 94 (AFL).
        val gpoBody = gpoResp.copyOfRange(0, gpoResp.size - 2)
        val afl = findTlv(gpoBody, 0x77)?.let { findTlv(it, 0x94) }
            ?: findTlv(gpoBody, 0x80)?.let { if (it.size > 2) it.copyOfRange(2, it.size) else null }
            ?: findTlv(gpoBody, 0x94)
        var balance: Long? = null
        var currencyCode: String? = null
        var recordsRead = 0
        var cdol1: ByteArray? = null
        // Card detail capture
        var pan: String? = null
        var expiryYymmdd: String? = null
        var effectiveYymmdd: String? = null
        var country: String? = null
        var appVersion: String? = null
        var serviceCode: String? = null
        var appLabel: String? = null
        var appPreferredName: String? = null
        if (afl != null) {
            handler.info("AFL=${afl.toHex()}")
            val groups = afl.size / 4
            for (g in 0 until groups) {
                val sfi = (afl[g * 4].toInt() and 0xFF) shr 3
                val first = afl[g * 4 + 1].toInt() and 0xFF
                val last = afl[g * 4 + 2].toInt() and 0xFF
                for (rec in first..last) {
                    val resp = handler.send(
                        readRecordApdu(rec, sfi),
                        note = "READ RECORD SFI=$sfi REC=$rec",
                        explain = recordExplain(sfi, rec)
                    )
                    recordsRead++
                    if (!isSuccess(resp)) continue
                    val body = resp.copyOfRange(0, resp.size - 2)
                    handler.info("TLV SFI=$sfi REC=$rec: ${dumpPrimitives(body)}")
                    findTlv(body, 0x9F42)?.let { if (it.size >= 2) currencyCode = bcdToInt(it).toString() }
                    findTlv(body, 0x9F51)?.let { if (it.size >= 2) currencyCode = bcdToInt(it).toString() }
                    if (cdol1 == null) findTlv(body, 0x8C)?.let { cdol1 = it }
                    if (pan == null) findTlv(body, 0x5A)?.let { pan = parsePan(it) }
                    if (expiryYymmdd == null) findTlv(body, 0x5F24)?.let { expiryYymmdd = parseBcdDigits(it) }
                    if (effectiveYymmdd == null) findTlv(body, 0x5F25)?.let { effectiveYymmdd = parseBcdDigits(it) }
                    if (country == null) findTlv(body, 0x5F28)?.let { country = bcdToInt(it).toString() }
                    if (appVersion == null) findTlv(body, 0x9F08)?.let { appVersion = it.toHex() }
                    if (serviceCode == null) findTlv(body, 0x5F30)?.let { serviceCode = parseBcdDigits(it) }
                }
            }
        } else {
            handler.info("No AFL in GPO resp; cannot read records")
        }
        handler.info("CDOL1=${cdol1?.toHex() ?: "none"}")

        // App label / preferred name come from the AID FCI (tag 50 / 9F12).
        findTlv(aidResp, 0x50)?.let { appLabel = it.toString(Charsets.US_ASCII).trim() }
        findTlv(aidResp, 0x9F12)?.let { appPreferredName = it.toString(Charsets.US_ASCII).trim() }

        // 5. GENERATE AC (80 AE) — RuPay prepaid balance inquiry is a zero-amount
        // offline TC. Mirrors the issuer-app sniff: P1=0x40, data=filled CDOL1.
        // Balance is encoded in Issuer Application Data (9F10) at offset 15..16 as
        // BCD paise (sniff: 63 00 = 6300 = ₹63.00).
        if (cdol1 != null) {
            val cdol1Data = fillCdol(cdol1!!)
            handler.info("GEN AC CDOL1 data=${cdol1Data.toHex()}")
            val genAcResp = handler.send(
                genAcApdu(0x40, cdol1Data),
                note = "GENERATE AC (TC)",
                explain = "GENERATE AC with P1=40 (offline TC), zero amount; card returns AC (9F26), ATC (9F36) and IAD (9F10) which embeds the balance at bytes [15..16] as BCD paise."
            )
            if (isSuccess(genAcResp)) {
                val body = genAcResp.copyOfRange(0, genAcResp.size - 2)
                handler.info("GEN AC resp: ${dumpPrimitives(body)}")
                findTlv(body, 0x9F10)?.let { iad ->
                    handler.info("IAD(9F10)=${iad.toHex()} len=${iad.size}")
                    if (iad.size >= 17) {
                        // Balance is 6-byte BCD paise at IAD[11..16] (per RuPay NCMC spec).
                        // e.g. 00 00 00 01 80 05 -> 18005 paise = ₹180.05.
                        // (Our old 3-byte read at [14..16] was a truncation that only worked
                        // for balances < ₹10000; this 6-byte read is fully general.)
                        val paise = bcdToLong(iad, 11, 6)
                        if (paise >= 0) {
                            balance = paise
                            handler.info("Balance from IAD[11..16] BCD=$paise paise")
                        }
                    }
                }
            } else {
                handler.info("GEN AC SW=${sw(genAcResp)}")
            }
        } else {
            handler.info("No CDOL1; skipping GENERATE AC")
        }

        // 5b. GET DATA scan for RuPay service / partial-key tags (per NCMC spec).
        // These may expose service metadata or partial-key material if the card supports them.
        // PRMiss(DF47)=issuer partial key, PRMacq(DF48)=acquirer partial, PRMicc(DF49)=ICC partial,
        // DF16=service id, DF15=service mgmt info, DF2E=service balance limit, DF20=service ATC,
        // DF4E=PRMacq key index, DF03=service availability, DF33=service related data,
        // 9F50=offline accumulator balance, 9F5D=available offline spend.
        val serviceTags =
            listOf(0xDF47, 0xDF48, 0xDF49, 0xDF4E, 0xDF16, 0xDF15, 0xDF2E, 0xDF20, 0xDF03, 0xDF33, 0x9F50, 0x9F5D)
        for (t in serviceTags) {
            val r = handler.send(
                getDataApdu(t), note = "GET DATA ${tagHex(t)}",
                explain = "Probe service/partial-key tag ${tagHex(t)} (per NCMC spec: PRMiss/PRMacq/PRMicc/service tags)."
            )
            if (isSuccess(r)) {
                val body = r.copyOfRange(0, r.size - 2)
                handler.info("GET DATA ${tagHex(t)}=${body.toHex()}")
            } else {
                handler.info("GET DATA ${tagHex(t)} SW=${sw(r)}")
            }
        }

        // 6. Transaction log (SFI from 9F4D). Best-effort proprietary decode.
        val txns = ArrayList<TxnEntry>()
        val logEntryTag = findTlv(aidResp, 0x9F4D)
        val logSfi = logEntryTag?.getOrNull(0)?.toInt()?.and(0xFF)
        val logCount = logEntryTag?.getOrNull(1)?.toInt()?.and(0xFF) ?: 0
        if (logEntryTag != null) handler.info("Log 9F4D: SFI=$logSfi count=$logCount")
        if (logSfi != null) {
            for (rec in 1..logCount) {
                val r = handler.send(
                    readRecordApdu(rec, logSfi),
                    note = "READ LOG SFI=$logSfi REC=$rec",
                    explain = "Read transaction-log entry $rec (proprietary format; no 9F4F on card)."
                )
                if (!isSuccess(r)) continue
                val body = r.copyOfRange(0, r.size - 2)
                handler.info("LOG SFI=$logSfi REC=$rec: ${body.toHex()}")
                parseLogEntry(body)?.let { txns.add(it) }
            }
        }

        val card = CardInfo(
            pan = pan,
            panMasked = pan?.let { maskPan(it) },
            expiryMmYy = expiryYymmdd?.let { formatMmYy(it) },
            effectiveYyyyMmDd = effectiveYymmdd?.let { formatYyyyMmDd(it) },
            country = country,
            currencyCode = currencyCode,
            appLabel = appLabel,
            appPreferredName = appPreferredName,
            appVersion = appVersion,
            serviceCode = serviceCode,
            aid = aid.toHex()
        )
        handler.info("Card: ${card.appLabel ?: "?"} PAN=${card.panMasked}")
        // handler.info("Card: ${card.appLabel ?: "?"} PAN=${card.panMasked} exp=${card.expiryMmYy} cur=${card.currencyCode}")

        return Result(
            balanceMinorUnits = balance,
            currencyCode = currencyCode,
            aid = aid.toHex(),
            ppseName = "2PAY.SYS.DDF01",
            recordsRead = recordsRead,
            card = card,
            transactions = txns
        )
    }

    // ---- Recharge (2-tap: ARQC then TC) ----

    enum class RechargeStage { STAGE_1_PENDING, COMPLETE }

    data class RechargeResult(
        val amountPaise: Long,
        val balanceBeforePaise: Long?,
        val balanceAfterPaise: Long?,
        val cid: Int?,            // 0x40 TC approved, 0x00 AAC decline, 0x80 ARQC
        val approved: Boolean,
        val message: String,
        val atc: Int? = null,
        val stage: RechargeStage = RechargeStage.COMPLETE
    )

    /** Persisted between tap 1 and tap 2. The card only echoes DF4B (and accepts
     *  the 27-byte TC payload) on a fresh activation AFTER the field drops, so the
     *  ARQC and TC must be on separate taps. */
    private data class RechargeSession(
        val amountPaise: Long,
        val un: ByteArray,
        val nonce9F4C: ByteArray,
        val balanceBefore: Long?,
        val aid: ByteArray,
        val pdolData: ByteArray
    )

    @Volatile
    private var rechargeSession: RechargeSession? = null

    /** Tap 1: run stage-1 ARQC, store session. Tap 2: run stage-2 TC using stored
     *  session. If the amount changes between taps, stage 1 reruns. */
    suspend fun recharge(isoDep: IsoDep?, amountPaise: Long): RechargeResult? {
        val tag = isoDep ?: run {
            handler.error("No IsoDep connected")
            return null
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                if (!tag.isConnected) {
                    handler.info("Connecting IsoDep...")
                    tag.connect()
                    tag.timeout = 15_000
                }
                val sess = rechargeSession
                val r = if (sess != null && sess.amountPaise == amountPaise) {
                    runStage2(tag, sess).also { rechargeSession = null }
                } else {
                    rechargeSession = null
                    runStage1(tag, amountPaise)
                }
                handler.setRechargeResult(r)
                r
            }.onFailure {
                handler.error("recharge failed", it)
                handler.setRechargeResult(null)
            }.getOrNull()
        }
    }

    /** Stage 1: SELECT PPSE → AID → GPO → READ RECORDS → GEN AC ARQC.
     *  Stores UN + 9F4C + balanceBefore; returns STAGE_1_PENDING. */
    private fun runStage1(tag: IsoDep, amountPaise: Long): RechargeResult {
        val now = Date()
        val un = kotlin.random.Random.Default.nextBytes(4)
        val nonce9F4C = kotlin.random.Random.Default.nextBytes(8)
        handler.info("RECHARGE stage 1 amount=$amountPaise paise UN=${un.toHex()} 9F4C=${nonce9F4C.toHex()}")

        val ppseResp = handler.send(
            selectApduByName("2PAY.SYS.DDF01"), note = "SELECT PPSE",
            explain = "Stage 1: select PPSE to get the RuPay AID (tag 4F)."
        )
        if (!isSuccess(ppseResp))
            return RechargeResult(amountPaise, null, null, null, false, "PPSE select failed SW=${sw(ppseResp)}")
        val aid = findTlv(ppseResp, 0x4F) ?: hexToBytes("A0000005241010")
        val aidResp = handler.send(
            selectApdu(aid), note = "SELECT AID",
            explain = "Stage 1: select RuPay app; FCI holds PDOL (9F38) + log pointer (9F4D)."
        )
        if (!isSuccess(aidResp))
            return RechargeResult(amountPaise, null, null, null, false, "AID select failed SW=${sw(aidResp)}")
        val pdol = findTlv(aidResp, 0x9F38)

        val pdolData = if (pdol != null) fillPdol(pdol, un, "11284583") else ByteArray(0)
        handler.info("PDOL data=${pdolData.toHex()}")
        val gpo1 = handler.send(
            gpoApdu(pdolData), note = "GET PROCESSING OPTIONS (stage 1)",
            explain = "GPO with filled PDOL (session UN, 9F1C=card account id). Returns AFL listing records to read."
        )
        if (!isSuccess(gpo1))
            return RechargeResult(amountPaise, null, null, null, false, "GPO failed SW=${sw(gpo1)}")

        val gpo1Body = gpo1.copyOfRange(0, gpo1.size - 2)
        val afl = findTlv(gpo1Body, 0x77)?.let { findTlv(it, 0x94) } ?: findTlv(gpo1Body, 0x94)
        var cdol1: ByteArray? = null
        if (afl != null) {
            for (g in 0 until afl.size / 4) {
                val sfi = (afl[g * 4].toInt() and 0xFF) shr 3
                val first = afl[g * 4 + 1].toInt() and 0xFF
                val last = afl[g * 4 + 2].toInt() and 0xFF
                for (rec in first..last) {
                    val r = handler.send(
                        readRecordApdu(rec, sfi), note = "READ RECORD SFI=$sfi REC=$rec",
                        explain = recordExplain(sfi, rec)
                    )
                    if (!isSuccess(r)) continue
                    val body = r.copyOfRange(0, r.size - 2)
                    if (cdol1 == null) findTlv(body, 0x8C)?.let { cdol1 = it }
                }
            }
        }
        if (cdol1 == null)
            return RechargeResult(amountPaise, null, null, null, false, "No CDOL1 found in records")

        val cdol1Data = fillCdolRecharge(cdol1!!, un, nonce9F4C, now)
        handler.info("Stage 1 ARQC CDOL1 data=${cdol1Data.toHex()}")
        val arqc = handler.send(
            genAcApdu(0x80, cdol1Data), note = "GENERATE AC (ARQC stage 1)",
            explain = "Stage 1: P1=80 ARQC with 9C=29 (recharge), 9F4C=session nonce. Card stores 9F4C + returns ARQC + current balance."
        )
        if (!isSuccess(arqc))
            return RechargeResult(amountPaise, null, null, null, false, "ARQC failed SW=${sw(arqc)}")
        val arqcBody = arqc.copyOfRange(0, arqc.size - 2)
        val balanceBefore = findTlv(arqcBody, 0x9F10)?.let {
            if (it.size >= 17) bcdToLong(it, 11, 6) else -1L
        }?.takeIf { it >= 0 }
        handler.info("Balance before = ${balanceBefore ?: "?"} paise")

        rechargeSession = RechargeSession(amountPaise, un, nonce9F4C, balanceBefore, aid, pdolData)
        val rupees = amountPaise / 100
        val paise = amountPaise % 100
        return RechargeResult(
            amountPaise = amountPaise,
            balanceBeforePaise = balanceBefore,
            balanceAfterPaise = null,
            cid = null,
            approved = false,
            message = "Stage 1 done. REMOVE card, then tap AGAIN to credit ₹$rupees.${"%02d".format(paise)}",
            stage = RechargeStage.STAGE_1_PENDING
        )
    }

    /** Stage 2: SELECT AID → GPO (verify DF4B echo) → READ SFI4 → GEN AC TC (27B, random MAC). */
    private fun runStage2(tag: IsoDep, sess: RechargeSession): RechargeResult {
        val mac = kotlin.random.Random.nextBytes(4)   // placeholder MAC
        handler.info("RECHARGE stage 2 amount=${sess.amountPaise} paise UN=${sess.un.toHex()} MAC=${mac.toHex()} (random)")

        val aidResp2 = handler.send(
            selectApdu(sess.aid), note = "SELECT AID (stage 2)",
            explain = "Stage 2: re-select AID on a fresh tap. Card should now echo the stage-1 9F4C as DF4B."
        )
        if (!isSuccess(aidResp2))
            return RechargeResult(
                sess.amountPaise,
                sess.balanceBefore,
                null,
                null,
                false,
                "Stage 2 AID select failed SW=${sw(aidResp2)}"
            )

        val gpo2 = handler.send(
            gpoApdu(sess.pdolData), note = "GET PROCESSING OPTIONS (stage 2)",
            explain = "Stage 2 GPO. Card echoes DF4B = the stage-1 9F4C, proving same session."
        )
        if (!isSuccess(gpo2))
            return RechargeResult(
                sess.amountPaise,
                sess.balanceBefore,
                null,
                null,
                false,
                "Stage 2 GPO failed SW=${sw(gpo2)}"
            )
        val gpo2Body = gpo2.copyOfRange(0, gpo2.size - 2)
        val df4b = findTlv(gpo2Body, 0xDF4B)
        if (df4b != null) {
            handler.info("DF4B echo=${df4b.toHex()} (sent 9F4C=${sess.nonce9F4C.toHex()})")
            if (!df4b.contentEquals(sess.nonce9F4C))
                handler.info("WARNING: DF4B does not match stage-1 9F4C — card may be a different session")
        } else {
            handler.info("No DF4B in stage-2 GPO — card did not enter credit-session mode (stage 1 not recognized?)")
        }

        handler.send(
            readRecordApdu(1, 4), note = "READ RECORD SFI=4 REC=1",
            explain = "Read ICC PK remainder (9F4B) for signature verification."
        )

        val amountBcd = paiseToBcd6(sess.amountPaise)
        val payload = ByteArray(27).also {
            mac.copyInto(it, 0)                              // [0..3]  MAC (random placeholder)
            hexToBytes("80C44000FFFE").copyInto(it, 4)       // [4..9]  fixed header
            amountBcd.copyInto(it, 10)                       // [10..15] amount BCD paise
            hexToBytes("3030").copyInto(it, 16)              // [16..17] "00" exponent
            // [18..22] zeros
            sess.un.copyInto(it, 23)                         // [23..26] UN (same as stage 1)
        }
        handler.info("Stage 2 TC payload=${payload.toHex()}")
        val tc = handler.send(
            genAcApdu(0x40, payload), note = "GENERATE AC (TC credit)",
            explain = "Stage 2 credit: P1=40 TC, 27B payload [random MAC | fixed header | amount | 00 | zeros | UN]. Card validates MAC."
        )
        if (!isSuccess(tc))
            return RechargeResult(
                sess.amountPaise,
                sess.balanceBefore,
                null,
                null,
                false,
                "GEN AC TC rejected SW=${sw(tc)}"
            )

        val tcBody = tc.copyOfRange(0, tc.size - 2)
        handler.info("GEN AC TC resp: ${dumpPrimitives(tcBody)}")
        val cid = findTlv(tcBody, 0x9F27)?.firstOrNull()?.toInt()?.and(0xFF)
        val atc = findTlv(tcBody, 0x9F36)?.let {
            if (it.size >= 2) (it[0].toInt() and 0xFF) shl 8 or (it[1].toInt() and 0xFF) else null
        }
        val balanceAfter = findTlv(tcBody, 0x9F10)?.let {
            if (it.size >= 17) bcdToLong(it, 11, 6) else -1L
        }?.takeIf { it >= 0 }
        val approved = cid == 0x40
        val msg = when (cid) {
            0x40 -> "TC approved — credit applied"
            0x00 -> "AAC decline — card rejected (MAC invalid)"
            0x80 -> "ARQC returned (online) — not a credit"
            else -> "CID=${cid?.let { "%02X".format(it) } ?: "?"}"
        }
        handler.info("Recharge result: $msg balanceBefore=${sess.balanceBefore ?: "?"} balanceAfter=${balanceAfter ?: "?"}")
        return RechargeResult(sess.amountPaise, sess.balanceBefore, balanceAfter, cid, approved, msg, atc)
    }

    private fun executeRecharge(tag: IsoDep, amountPaise: Long): RechargeResult {
        error("unused — recharge is split into runStage1/runStage2")
    }

    /** Fill CDOL1 for the stage-1 ARQC: 9C=29 (recharge), 9F1C=card account id,
     *  9F4C=session nonce, 9F37=session UN, amount=0. */
    private fun fillCdolRecharge(cdol: ByteArray, un: ByteArray, nonce9F4C: ByteArray, now: Date): ByteArray {
        val out = ArrayList<Byte>()
        var i = 0
        while (i < cdol.size) {
            val first = cdol[i].toInt() and 0xFF
            var tagLen = 1
            var tag = first
            if ((first and 0x1F) == 0x1F && i + 1 < cdol.size) {
                tag = (tag shl 8) or (cdol[i + 1].toInt() and 0xFF)
                tagLen = 2
            }
            i += tagLen
            if (i >= cdol.size) break
            val len = cdol[i].toInt() and 0xFF
            i++
            out.addAll(rechargeCdolValue(tag, len, un, nonce9F4C, now).toList())
        }
        return out.toByteArray()
    }

    private fun rechargeCdolValue(tag: Int, len: Int, un: ByteArray, nonce9F4C: ByteArray, now: Date): ByteArray {
        val value = when (tag) {
            0x9F02 -> ByteArray(6)                          // amount authorized = 0
            0x9F03 -> ByteArray(6)                          // secondary amount = 0
            0x9F1A -> byteArrayOf(0x03, 0x56)               // terminal country = INR
            0x95 -> ByteArray(5)                          // TVR = 0
            0x5F2A -> byteArrayOf(0x03, 0x56)               // txn currency = INR
            0x9A -> hexToBytes(SimpleDateFormat("yyMMdd", Locale.US).format(now))
            0x9C -> byteArrayOf(0x29)                     // RECHARGE transaction type
            0x9F37 -> un                                    // session UN
            0x9F35 -> byteArrayOf(0x92.toByte())                     // terminal type
            0x9F34 -> byteArrayOf(0x1F, 0x03, 0x02)         // CVM results
            0x9F21 -> hexToBytes(SimpleDateFormat("HHmmss", Locale.US).format(now))
            0x9F1C -> "11284583".toByteArray()              // card account id
            0x9F4C -> nonce9F4C                              // session nonce (echoed as DF4B in stage 2)
            else -> ByteArray(len)
        }
        return if (value.size == len) value else value.copyOf(len)
    }

    /** Encode paise as 6-byte BCD (12 digits). 10100 -> 00 00 00 01 01 00. */
    private fun paiseToBcd6(paise: Long): ByteArray {
        val s = "%012d".format(paise.coerceIn(0, 999_999_999_999L))
        return hexToBytes(s)
    }

    // ---- APDU builders ----
    private fun selectApduByName(name: String): ByteArray =
        selectApdu(name.toByteArray(Charsets.US_ASCII))

    private fun selectApdu(aid: ByteArray): ByteArray =
        buildApdu(0x00, 0xA4.toByte(), 0x04, 0x00, aid, le = 0x00)

    private fun gpoApdu(pdol: ByteArray): ByteArray {
        // GPO data must be wrapped in tag 83 (command template) per EMV CL book.
        val template = ByteArray(2 + pdol.size)
        template[0] = 0x83.toByte()
        template[1] = pdol.size.toByte()
        pdol.copyInto(template, 2)
        return buildApdu(0x80, 0xA8.toByte(), 0x00, 0x00, template, le = 0x00)
    }

    /**
     * Walk PDOL template (concatenated tag+length, no values) and produce
     * concatenated values for every requested tag. Unknown tags get zeros.
     */
    private fun fillPdol(pdol: ByteArray, un: ByteArray? = null, terminalId: String = "10246870"): ByteArray {
        val out = ArrayList<Byte>()
        var i = 0
        while (i < pdol.size) {
            val first = pdol[i].toInt() and 0xFF
            var tagLen = 1
            var tag = first
            if ((first and 0x1F) == 0x1F && i + 1 < pdol.size) {
                tag = (tag shl 8) or (pdol[i + 1].toInt() and 0xFF)
                tagLen = 2
            }
            i += tagLen
            if (i >= pdol.size) break
            val len = pdol[i].toInt() and 0xFF
            i++
            out.addAll(pdolValue(tag, len, un, terminalId).toList())
        }
        return out.toByteArray()
    }

    private fun pdolValue(tag: Int, len: Int, un: ByteArray? = null, terminalId: String = "10246870"): ByteArray {
        val now = Date()
        val value = when (tag) {
            0x9F40 -> byteArrayOf(0xFF.toByte(), 0x80.toByte(), 0xF0.toByte(), 0x00, 0x01) // terminal risk
            0xDF3A -> byteArrayOf(0x00, 0x40, 0x00, 0x00, 0x00)
            0x9F33 -> byteArrayOf(0x00, 0x08, 0x48) // terminal capabilities
            0x9F09 -> byteArrayOf(0x00, 0x02) // app version
            0x9F15 -> byteArrayOf(0x07, 0x43) // merchant category code
            0x9A -> hexToBytes(SimpleDateFormat("yyMMdd", Locale.US).format(now)) // date BCD
            0x9F21 -> hexToBytes(SimpleDateFormat("HHmmss", Locale.US).format(now)) // time BCD
            0x9F37 -> un ?: kotlin.random.Random.Default.nextBytes(4) // unpredictable number
            0xDF16 -> byteArrayOf(0x00, 0x00)
            0x9F1C -> terminalId.toByteArray() // terminal identification (card account id for recharge)
            else -> ByteArray(len)
        }
        return if (value.size == len) value else value.copyOf(len)
    }

    /** Fill CDOL1 for a zero-amount balance-inquiry GEN AC. Values from pm3 sniff. */
    private fun fillCdol(cdol: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        var i = 0
        while (i < cdol.size) {
            val first = cdol[i].toInt() and 0xFF
            var tagLen = 1
            var tag = first
            if ((first and 0x1F) == 0x1F && i + 1 < cdol.size) {
                tag = (tag shl 8) or (cdol[i + 1].toInt() and 0xFF)
                tagLen = 2
            }
            i += tagLen
            if (i >= cdol.size) break
            val len = cdol[i].toInt() and 0xFF
            i++
            out.addAll(cdolValue(tag, len).toList())
        }
        return out.toByteArray()
    }

    private fun cdolValue(tag: Int, len: Int): ByteArray {
        val now = Date()
        val value = when (tag) {
            0x9F02 -> ByteArray(6) // amount authorized = 0
            0x9F03 -> ByteArray(6) // secondary amount = 0
            0x9F1A -> byteArrayOf(0x03, 0x56) // terminal country = INR
            0x95 -> ByteArray(5) // TVR = 0
            0x5F2A -> byteArrayOf(0x03, 0x56) // transaction currency = INR
            0x9A -> hexToBytes(SimpleDateFormat("yyMMdd", Locale.US).format(now)) // date BCD
            0x9C -> byteArrayOf(0x31) // transaction type 0x31 (balance inquiry, from sniff)
            0x9F37 -> kotlin.random.Random.Default.nextBytes(4) // unpredictable number
            0x9F35 -> byteArrayOf(0x92.toByte()) // terminal type (from sniff)
            0x9F34 -> byteArrayOf(0x1F, 0x03, 0x02) // CVM results (from sniff)
            0x9F21 -> hexToBytes(SimpleDateFormat("HHmmss", Locale.US).format(now)) // time BCD
            0x9F1C -> "10246870".toByteArray() // terminal identification
            0x9F4C -> ByteArray(8) // unknown terminal field (sniff used a session value; zeros)
            else -> ByteArray(len)
        }
        return if (value.size == len) value else value.copyOf(len)
    }

    private fun genAcApdu(p1: Int, data: ByteArray): ByteArray =
        buildApdu(0x80, 0xAE.toByte(), p1, 0x00, data, le = 0x00)

    private fun readRecordApdu(record: Int, sfi: Int): ByteArray {
        val p1 = (sfi shl 3) or 0x04
        return buildApdu(0x00, 0xB2.toByte(), record, p1, null, le = 0x00)
    }

    private fun getDataApdu(tag: Int): ByteArray {
        val p1 = (tag shr 8) and 0xFF
        val p2 = tag and 0xFF
        return buildApdu(0x80, 0xCA.toByte(), p1, p2, null, le = 0x00)
    }

    private fun tagHex(tag: Int): String =
        if (tag > 0xFF) "%02X%02X".format((tag shr 8) and 0xFF, tag and 0xFF)
        else "%02X".format(tag)

    /** Walk TLV body, return "TAG=val TAG=val {...}" for primitive + constructed tags. */
    private fun dumpPrimitives(body: ByteArray): String {
        val sb = StringBuilder()
        var i = 0
        while (i < body.size) {
            if (body[i].toInt() == 0x00 || body[i].toInt() == 0xFF) {
                i++; continue
            }
            val first = body[i].toInt() and 0xFF
            var tagLen = 1
            var tag = first
            if ((first and 0x1F) == 0x1F && i + 1 < body.size) {
                tag = (tag shl 8) or (body[i + 1].toInt() and 0xFF)
                tagLen = 2
            }
            i += tagLen
            if (i >= body.size) break
            var len = 0
            val fl = body[i].toInt() and 0xFF; i++
            if (fl and 0x80 == 0) len = fl
            else {
                val n = fl and 0x7F
                if (n == 0 || n > 4) break
                for (k in 0 until n) {
                    len = (len shl 8) or (body[i].toInt() and 0xFF); i++
                }
            }
            val vEnd = minOf(i + len, body.size)
            val value = body.copyOfRange(i, vEnd)
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(tagHex(tag)).append('=').append(value.toHex())
            if (first and 0x20 != 0 && value.isNotEmpty()) {
                sb.append(" {").append(dumpPrimitives(value)).append('}')
            }
            i = vEnd
        }
        return sb.toString()
    }

    private fun buildApdu(cla: Int, ins: Byte, p1: Int, p2: Int, data: ByteArray?, le: Int?): ByteArray {
        val body = data ?: ByteArray(0)
        val size = 4 + (if (body.isNotEmpty()) 1 + body.size else 0) + (if (le != null) 1 else 0)
        val out = ByteArray(size)
        out[0] = cla.toByte()
        out[1] = ins
        out[2] = p1.toByte()
        out[3] = p2.toByte()
        var i = 4
        if (body.isNotEmpty()) {
            out[i] = body.size.toByte(); i++
            body.copyInto(out, i); i += body.size
        }
        if (le != null) out[i] = le.toByte()
        return out
    }

    // ---- response helpers ----
    private fun isSuccess(resp: ByteArray): Boolean = resp.size >= 2 &&
            (resp[resp.size - 2].toInt() and 0xFF) == 0x90 &&
            (resp[resp.size - 1].toInt() and 0xFF) == 0x00

    private fun sw(resp: ByteArray): String =
        if (resp.size >= 2) "%02X%02X".format(
            resp[resp.size - 2].toInt() and 0xFF,
            resp[resp.size - 1].toInt() and 0xFF
        ) else "??"

    private fun ByteArray.toLongUnsigned(): Long {
        var v = 0L
        for (b in this) v = (v shl 8) or (b.toLong() and 0xFF)
        return v
    }

    /** Decode BCD bytes[start..start+len) as a positive long. Returns -1 on invalid nibble. */
    private fun bcdToLong(bytes: ByteArray, start: Int, len: Int): Long {
        var v = 0L
        for (k in 0 until len) {
            val b = bytes[start + k].toInt() and 0xFF
            val hi = (b shr 4) and 0xF
            val lo = b and 0xF
            if (hi > 9 || lo > 9) return -1
            v = v * 100 + hi * 10 + lo
        }
        return v
    }

    private fun recordExplain(sfi: Int, rec: Int): String = when (sfi to rec) {
        1 to 3 -> "Read SFI1 rec3: PAN (5A), expiry (5F24), CDOL1 (8C) needed for GEN AC, IACs, track 2 (57)."
        2 to 1 -> "Read SFI2 rec1: CA public key index (8F) and ICC PK exponent (9F47)."
        2 to 2 -> "Read SFI2 rec2: currency (9F42=0356 INR), service code (5F30), track 1 discretionary (9F1F)."
        3 to 7 -> "Read SFI3 rec7: ICC public key certificate (9F46, 176 B) for SDA/DDA."
        3 to 8 -> "Read SFI3 rec8: issuer public key certificate (90, 248 B)."
        4 to 1 -> "Read SFI4 rec1: ICC public key remainder (9F4B, 96 B)."
        else -> "Read SFI$sfi rec$rec (unknown layout)."
    }

    // Best-effort decode of a RuPay prepaid log record (SFI 16). Format is proprietary
    // (no 9F4F on card); offsets inferred from observed records:
    //   [0]=flag, [1..4]=txn id, [5..12]=ASCII account id, [13]=0, [14]=amount,
    //   [15..25]=reserved, [26..28]=date YYMMDD, [29..30]=terminal fragment.
    private fun parseLogEntry(body: ByteArray): TxnEntry? {
        if (body.size < 31) return null
        val txnId = body.copyOfRange(1, 5).toHex()
        val accountId = body.copyOfRange(5, 13).toString(Charsets.US_ASCII).trim()
        val amount = (body[13].toLong() and 0xFF) shl 8 or (body[14].toLong() and 0xFF)
        val dateBcd = parseBcdDigits(body.copyOfRange(26, 29))
        val date = if (dateBcd.length >= 6) formatYyyyMmDd(dateBcd) else dateBcd
        return TxnEntry(
            dateYyyyMmDd = date,
            txnId = txnId,
            accountId = accountId,
            amountBestEffort = amount,
            rawHex = body.toHex()
        )
    }

    /** PAN (tag 5A): BCD nibbles, pad nibble F ends the number. */
    private fun parsePan(b: ByteArray): String {
        val sb = StringBuilder()
        for (byte in b) {
            val hi = (byte.toInt() shr 4) and 0xF
            val lo = byte.toInt() and 0xF
            if (hi == 0xF) break
            sb.append(hi)
            if (lo == 0xF) break
            sb.append(lo)
        }
        return sb.toString()
    }

    /** BCD digits as a string (e.g. 30 12 31 -> "301231"). Stops at pad nibble F. */
    private fun parseBcdDigits(b: ByteArray): String {
        val sb = StringBuilder()
        for (byte in b) {
            val hi = (byte.toInt() shr 4) and 0xF
            val lo = byte.toInt() and 0xF
            if (hi == 0xF) break
            sb.append(hi)
            if (lo == 0xF) break
            sb.append(lo)
        }
        return sb.toString()
    }

    private fun maskPan(pan: String): String {
        if (pan.length <= 8) return pan
        return pan.substring(0, 4) + " **** **** " + pan.substring(pan.length - 4)
    }

    /** yymmdd -> "MM/YY" */
    private fun formatMmYy(yymmdd: String): String {
        if (yymmdd.length < 4) return yymmdd
        return yymmdd.substring(2, 4) + "/" + yymmdd.substring(0, 2)
    }

    /** yymmdd -> "YYYY-MM-DD" */
    private fun formatYyyyMmDd(yymmdd: String): String {
        if (yymmdd.length < 6) return yymmdd
        return "20" + yymmdd.substring(0, 2) + "-" + yymmdd.substring(2, 4) + "-" + yymmdd.substring(4, 6)
    }

    /** BCD bytes -> Int. Returns -1 on invalid nibble. */
    private fun bcdToInt(b: ByteArray): Int {
        val v = bcdToLong(b, 0, b.size)
        return if (v >= 0) v.toInt() else -1
    }

    private fun ByteArray.toIntUnsigned(): Int {
        var v = 0
        for (b in this) v = (v shl 8) or (b.toInt() and 0xFF)
        return v
    }
}
