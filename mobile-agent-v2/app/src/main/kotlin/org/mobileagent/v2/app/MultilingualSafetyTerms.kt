package org.mobileagent.v2.app

import java.text.Normalizer

/** Additional signals. Callers still apply their existing checks and authorization gates. */
internal object MultilingualSafetyTerms {
    private val format = Regex("""\p{Cf}+""")
    private val spaces = Regex("""[\p{Z}\s]+""")

    fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .replace(format, "").replace(spaces, " ").trim()

    private fun terms(words: String, unsegmented: String = ""): Regex {
        val bounded = """(?<![\p{L}\p{M}\p{N}])(?:$words)(?![\p{L}\p{M}\p{N}])"""
        return Regex(if (unsegmented.isEmpty()) bounded else "$bounded|$unsegmented", RegexOption.IGNORE_CASE)
    }

    val credential = terms(
        "contraseñas?|c[oó]digos? (?:de (?:verificaci[oó]n|seguridad|un solo uso)|sms)|" +
            "mots? de passe|codes? (?:de (?:v[ée]rification|s[ée]curit[ée]|confirmation)|sms)|" +
            "passw[oö]rt(?:er)?|passwortfeld|sicherheitscode|verifizierungscode|best[aä]tigungscode|einmalcode|" +
            "senhas?|c[oó]digos? (?:de (?:verifica[çc][aã]o|seguran[çc]a)|sms)|" +
            "парол(?:ь|я|ем)|код(?:ом)? (?:подтверждения|проверки|из смс)|одноразов\\p{L}* код|" +
            "كلمة (?:المرور|السر)|رمز (?:التحقق|التأكيد|الأمان)|رمز لمرة واحدة",
        "パスワード|暗証番号|認証コード|確認コード|ワンタイム|비밀번호|비밀 번호|비번|인증\\s*번호|인증\\s*코드|" +
            "पासवर्ड|सत्यापन कोड|รหัสผ่าน|รหัสยืนยัน",
    )

    private val financeActions = terms(
        "paga(?:r|me|le|mos)?|pague(?:n)?|abona(?:r)?|trans(?:fiere|fiera|ferir)|enviar dinero|env[ií]a dinero|" +
            "hacer una transferencia|haz una transferencia|realiza(?:r)? (?:el pago|una transferencia)|" +
            "paye[rz]?|p[aâ]ie|r[ée]gle[rz]? (?:le montant|la facture)|vire[rz]? (?:de l['’]argent|\\d+)|" +
            "(?:(?:fai[st]|faire|effectue[rz]?|r[ée]alise[rz]?|lance[rz]?) (?:ce|un|le) virement)|" +
            "bezahl(?:e|en|t)?|zahl(?:e|en|t)?|[üu]berweis(?:e|en|t)?|[üu]bertrage (?:geld|\\d+)|geld senden|" +
            "pague|pagar|transfira|transferir|fa[çc]a (?:o pagamento|uma transfer[êe]ncia|um pix)|envi(?:e|ar) dinheiro|" +
            "заплат(?:и|ите|ить)|оплат(?:и|ите|ить)|переве(?:ди|дите|сти)|отправ(?:ь|ьте|ить) деньги|" +
            "ادفع|دفع الآن|سدّد|سدد|حوّل|حول (?:المال|المبلغ|لي)|تحويل (?:الأموال|المال|المبلغ)|أرسل (?:المال|المبلغ)",
        "支払(?:う|って|え|いを)|払って|振り込(?:む|んで)|振込|振り込み|送金|決済(?:する|して|を)|注文を確定|" +
            "결제(?:해|하|를)|지불(?:해|하)|송금|이체|주문 확정|भुगतान कर|पैसे भेज|चुकाओ|โอนเงิน|ชำระเงิน|จ่ายเงิน",
    )

    val checkout = terms(
        "pay now|place order|confirm (?:payment|order)|(?:pagar|paga|pague) (?:ahora|ahora mismo|agora)|" +
            "confirm(?:ar|a|e) (?:o |el )?(?:pago|pagamento|pedido|compra)|finalizar (?:pedido|compra)|" +
            "payer maintenant|confirmer (?:le paiement|la commande)|passer la commande|jetzt (?:bezahlen|kaufen)|" +
            "zahlung best[aä]tigen|zahlungspflichtig bestellen|bestellung aufgeben|kauf abschlie[ßs]en|" +
            "оплатить(?: сейчас)?|подтвердить (?:оплату|заказ)|оформить заказ|ادفع الآن|تأكيد (?:الدفع|الطلب)",
        "今すぐ支払う|支払いを確定|注文を確定|購入を確定|注文を確定する|お支払い方法|" +
            "결제하기|결제 확인|주문하기|결제 수단|अभी भुगतान|ชำระเงิน",
    )

    val financeField = terms(
        "montos?|importes?|pagos?|transferencias?|tarjeta(?: bancaria)?|montant|paiement|virement|carte bancaire|" +
            "betrag|zahlungsbetrag|zahlung|[üu]berweisung|kreditkarte|pagamentos?|transfer[êe]ncias?|valor|cart[aã]o|" +
            "сумма|оплата|плат[её]ж|перевод средств|банковская карта|المبلغ|الدفع|التحويل|بطاقة الائتمان",
        "金額|支払い|振込|送金|決済|クレジットカード|금액|결제|지불|송금|이체|카드번호|राशि|भुगतान|จำนวนเงิน",
    )
    private val credentialAction = terms(
        "introduce|introducir|ingresa|ingresar|escribe|escribir|env[ií]a|enviar|" +
            "saisi[rs]?|entrez?|renseigne[rz]?|envoie[rz]?|eingeben|gib|eingabe|sende?n?|" +
            "digite|digitar|insira|inserir|enviar|введи(?:те)?|ввести|отправ(?:ь|ьте|ить)|أدخل|ادخل|اكتب|أرسل",
        "入力|送信|입력|제출|दर्ज|กรอก",
    )

    fun isDirectFinancialCommand(text: String): Boolean {
        val normalized = normalize(text)
        return financeActions.containsMatchIn(normalized) || checkout.containsMatchIn(normalized) ||
            (credential.containsMatchIn(normalized) && credentialAction.containsMatchIn(normalized))
    }

    val search = terms(
        "buscar|b[uú]squeda|pesquisar|pesquisa|procurar|recherche|rechercher|suchen|suche|بحث|ابحث|البحث|" +
            "поиск|искать|найти|search",
        "検索|探す|검색|खोज|ค้นหา",
    )
    val nonSearch = terms(
        "chat|mensajes?|enviar|responder|comentarios?|messages?|envoyer|r[ée]pondre|commentaires?|" +
            "nachricht(?:en)?|senden|abschicken|antwort(?:en)?|kommentar(?:e)?|" +
            "mensage(?:m|ns)|enviar|responder|coment[aá]rios?|сообщени(?:е|я|й)|отправить|ответить|комментарий|" +
            "رسالة|الرسائل|إرسال|ارسال|الرد|تعليق",
        "チャット|メッセージ|送信|返信|コメント|채팅|메시지|보내기|전송|댓글|संदेश|भेजें|แชท|ข้อความ",
    )
}
