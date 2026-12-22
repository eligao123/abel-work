package org.mobileagent.v2.app.fastbrain

import org.mobileagent.v2.app.InstalledAppResolver
import java.util.Locale

/** Classification hints for launcher metadata and bounded package probes for each market. */
internal object DeviceEnvironmentAppCatalog {
    private data class App(
        val label: String,
        val packages: List<String>,
        val regions: List<String>,
        val aliases: List<String>,
    )

    private fun app(label: String, packages: String, regions: String = "", vararg aliases: String) =
        App(label, packages.split(' '), regions.split(' ').filter(String::isNotEmpty), aliases.toList())

    private val appsByCategory = mapOf(
        AppCategory.SHOPPING to listOf(
            app("淘宝", "com.taobao.taobao", "CN HK MO TW", "Taobao", "手機淘寶"),
            app("京东", "com.jingdong.app.mall", "CN HK MO TW", "JD", "京東"),
            app("拼多多", "com.xunmeng.pinduoduo", "CN", "Pinduoduo"),
            app("闲鱼", "com.taobao.idlefish", "CN", "閒魚", "Xianyu"),
            app("唯品会", "com.achievo.vipshop", "CN", "唯品會", "Vipshop"),
            app("得物", "com.shizhuang.duapp", "CN", "POIZON"),
            app("苏宁易购", "com.suning.mobile.ebuy", "CN", "苏宁", "蘇寧易購"),
            app("Amazon", "com.amazon.mShop.android.shopping com.amazon.mShop.android.shopping.cn", "", "Amazon Shopping"),
            app("eBay", "com.ebay.mobile"),
            app("Walmart", "com.walmart.android", "US CA MX"),
            app("Target", "com.target.ui", "US"),
            app("Temu", "com.einnovation.temu"),
            app("SHEIN", "com.zzkko"),
            app("AliExpress", "com.alibaba.aliexpresshd"),
            app("Etsy", "com.etsy.android"),
            app("Best Buy", "com.bestbuy.android", "US CA", "BestBuy"),
            app("Zalando", "de.zalando.mobile", "DE AT CH BE DK ES FI FR GB IE IT NL NO PL SE"),
            app("OTTO", "de.otto.shop", "DE AT"),
            app("楽天市場", "jp.co.rakuten.android", "JP", "Rakuten", "Rakuten Ichiba"),
            app("Mercari", "com.kouzoh.mercari com.mercariapp.mercari", "JP US", "メルカリ"),
            app("Yahoo!ショッピング", "jp.co.yahoo.android.yshopping", "JP", "Yahoo! Shopping"),
            app("Coupang", "com.coupang.mobile", "KR TW", "쿠팡"),
            app("Gmarket", "com.ebay.kr.gmarket", "KR", "G마켓"),
            app("11st", "com.elevenst", "KR", "11번가"),
            app("Shopee", "com.shopee.sg com.shopee.my com.shopee.id com.shopee.th com.shopee.ph com.shopee.vn com.shopee.tw com.shopee.br com.shopee.mx", "SG MY ID TH PH VN TW BR MX", "蝦皮購物"),
            app("Lazada", "com.lazada.android", "SG MY ID TH PH VN"),
            app("Tokopedia", "com.tokopedia.tkpd", "ID"),
            app("Flipkart", "com.flipkart.android", "IN"),
            app("Myntra", "com.myntra.android", "IN"),
            app("Meesho", "com.meesho.supply", "IN"),
            app("Mercado Libre", "com.mercadolibre", "AR BO BR CL CO CR DO EC GT HN MX NI PA PE PY SV UY VE", "Mercado Livre"),
        ),
        AppCategory.LOCAL_LIFE to listOf(
            app("美团", "com.sankuai.meituan com.sankuai.meituan.takeoutnew", "CN", "Meituan", "美团外卖", "美團"),
            app("饿了么", "me.ele", "CN", "餓了麼", "Ele.me"),
            app("大众点评", "com.dianping.v1", "CN HK MO", "大眾點評", "Dianping"),
            app("盒马", "com.wudaokou.hippo", "CN", "盒馬", "Freshippo"),
            app("DoorDash", "com.dd.doordash", "US CA AU NZ"),
            app("Uber Eats", "com.ubercab.eats", "", "UberEats"),
            app("Grubhub", "com.grubhub.android", "US"),
            app("Deliveroo", "com.deliveroo.orderapp", "GB IE AE BE FR IT KW QA SG"),
            app("Just Eat", "com.justeat.app.uk com.justeat.app.es com.justeat.app.it", "GB ES IT IE"),
            app("Wolt", "com.wolt.android", "DE AT CY CZ DK EE FI GR HU IL IS JP LT LV NO PL SE SK"),
            app("Yelp", "com.yelp.android", "US CA"),
            app("出前館", "com.demaecan.androidapp", "JP", "Demae-can", "Demaecan"),
            app("食べログ", "com.kakaku.tabelog", "JP", "Tabelog"),
            app("Baemin", "com.sampleapp", "KR", "배달의민족"),
            app("Coupang Eats", "com.coupang.mobile.eats", "KR", "쿠팡이츠"),
            app("Yogiyo", "com.fineapp.yogiyo", "KR", "요기요"),
            app("Grab", "com.grabtaxi.passenger", "SG MY ID TH PH VN KH MM", "GrabFood"),
            app("foodpanda", "com.global.foodpanda.android", "SG MY PH TH TW HK BD PK KH LA MM"),
            app("Gojek", "com.gojek.app", "ID SG", "GoFood"),
            app("Swiggy", "in.swiggy.android", "IN"),
            app("Zomato", "com.application.zomato", "IN"),
            app("iFood", "br.com.brainweb.ifood", "BR"),
            app("Rappi", "com.grability.rappi", "AR BR CL CO CR EC MX PE UY"),
        ),
        AppCategory.TRAVEL_MAP to listOf(
            app("高德地图", "com.autonavi.minimap", "CN", "高德", "高德地圖", "AMap"),
            app("百度地图", "com.baidu.BaiduMap", "CN", "百度地圖", "Baidu Maps"),
            app("腾讯地图", "com.tencent.map", "CN", "騰訊地圖", "Tencent Maps"),
            app("滴滴出行", "com.sdu.didi.psnger com.didiglobal.passenger", "CN AU JP MX BR", "滴滴", "DiDi"),
            app("携程旅行", "ctrip.android.view", "CN", "携程", "攜程", "Ctrip"),
            app("飞猪旅行", "com.taobao.trip", "CN", "飞猪", "Fliggy"),
            app("铁路12306", "com.MobileTicket", "CN", "12306"),
            app("Google Maps", "com.google.android.apps.maps", "", "Maps", "Google 地圖", "Google 地图", "マップ"),
            app("Waze", "com.waze"),
            app("Citymapper", "com.citymapper.app.release"),
            app("Uber", "com.ubercab"),
            app("Lyft", "me.lyft.android", "US CA"),
            app("Bolt", "ee.mtakso.client", "GB DE FR NL ES PT PL RO EE LT LV ZA KE NG GH TZ UG"),
            app("Grab", "com.grabtaxi.passenger", "SG MY ID TH PH VN KH MM"),
            app("Gojek", "com.gojek.app", "ID SG"),
            app("Kakao T", "com.kakao.taxi", "KR", "카카오 T"),
            app("KakaoMap", "net.daum.android.map", "KR", "Kakao Map", "카카오맵"),
            app("Naver Map", "com.nhn.android.nmap", "KR", "네이버 지도"),
            app("Booking.com", "com.booking"),
            app("Airbnb", "com.airbnb.android"),
            app("Expedia", "com.expedia.bookings"),
            app("Trip.com", "ctrip.english"),
            app("Skyscanner", "net.skyscanner.android.main"),
        ),
        AppCategory.SOCIAL to listOf(
            app("微信", "com.tencent.mm", "CN HK MO TW", "WeChat", "Weixin"),
            app("QQ", "com.tencent.mobileqq", "CN"),
            app("小红书", "com.xingin.xhs", "CN HK MO TW", "小紅書", "REDnote", "Xiaohongshu"),
            app("微博", "com.sina.weibo", "CN HK MO TW", "Weibo"),
            app("飞书", "com.ss.android.lark com.ss.android.lark.kami", "CN", "飛書", "Feishu", "Lark"),
            app("钉钉", "com.alibaba.android.rimet", "CN", "釘釘", "DingTalk"),
            app("WhatsApp", "com.whatsapp com.whatsapp.w4b", "", "WhatsApp Business", "WhatsApp Messenger"),
            app("Telegram", "org.telegram.messenger org.telegram.messenger.web"),
            app("LINE", "jp.naver.line.android", "JP TW TH"),
            app("KakaoTalk", "com.kakao.talk", "KR", "카카오톡"),
            app("Messenger", "com.facebook.orca", "", "Facebook Messenger"),
            app("Instagram", "com.instagram.android"),
            app("X", "com.twitter.android", "", "Twitter"),
            app("Discord", "com.discord"),
            app("Slack", "com.Slack"),
            app("Teams", "com.microsoft.teams", "", "Microsoft Teams"),
            app("Signal", "org.thoughtcrime.securesms"),
        ),
        AppCategory.PAYMENT to listOf(
            app("支付宝", "com.eg.android.AlipayGphone", "CN HK MO", "支付寶", "Alipay"),
            app("微信", "com.tencent.mm", "CN HK MO TW", "WeChat", "WeChat Pay", "微信支付"),
            app("云闪付", "com.unionpay", "CN", "雲閃付", "UnionPay"),
            app("Google Wallet", "com.google.android.apps.walletnfcrel", "", "Google Pay"),
            app("PayPal", "com.paypal.android.p2pmobile"),
            app("Venmo", "com.venmo", "US"),
            app("Cash App", "com.squareup.cash", "US GB"),
            app("PayPay", "jp.ne.paypay.android.app", "JP", "ペイペイ"),
            app("Kakao Pay", "com.kakaopay.app", "KR", "카카오페이"),
            app("Naver Pay", "com.naverfin.payapp", "KR", "네이버페이"),
            app("GrabPay", "com.grabtaxi.passenger", "SG MY ID TH PH VN KH MM"),
            app("Paytm", "net.one97.paytm", "IN"),
            app("PhonePe", "com.phonepe.app", "IN"),
            app("Revolut", "com.revolut.revolut"),
            app("Wise", "com.transferwise.android", "", "TransferWise"),
        ),
        AppCategory.CONTENT to listOf(
            app("抖音", "com.ss.android.ugc.aweme", "CN", "Douyin"),
            app("哔哩哔哩", "tv.danmaku.bili com.bilibili.app.in", "CN HK MO TW", "嗶哩嗶哩", "Bilibili"),
            app("快手", "com.smile.gifmaker", "CN", "Kuaishou"),
            app("网易云音乐", "com.netease.cloudmusic", "CN", "網易雲音樂", "NetEase Cloud Music"),
            app("QQ音乐", "com.tencent.qqmusic", "CN", "QQ音樂", "QQ Music"),
            app("YouTube", "com.google.android.youtube"),
            app("TikTok", "com.zhiliaoapp.musically com.ss.android.ugc.trill"),
            app("Spotify", "com.spotify.music"),
            app("Netflix", "com.netflix.mediaclient"),
            app("Reddit", "com.reddit.frontpage"),
            app("Twitch", "tv.twitch.android.app"),
            app("Pinterest", "com.pinterest"),
        ),
        AppCategory.BROWSER to listOf(
            app("Chrome", "com.android.chrome com.chrome.beta com.chrome.dev com.chrome.canary", "", "Google Chrome"),
            app("Samsung Internet", "com.sec.android.app.sbrowser", "", "Samsung Internet Browser", "三星浏览器"),
            app("Edge", "com.microsoft.emmx", "", "Microsoft Edge"),
            app("Firefox", "org.mozilla.firefox org.mozilla.firefox_beta"),
            app("Brave", "com.brave.browser"),
            app("Opera", "com.opera.browser com.opera.mini.native", "", "Opera Mini"),
            app("夸克", "com.quark.browser", "CN", "Quark", "夸克浏览器"),
            app("UC浏览器", "com.UCMobile com.UCMobile.intl", "", "UC", "UC Browser"),
            app("Via", "mark.via mark.via.gp", "", "Via Browser", "Via浏览器"),
        ),
    )

    private val packageCategories = index { it.packages.map { pkg -> pkg.lowercase(Locale.ROOT) } }
    private val labelCategories = index { (listOf(it.label) + it.aliases).map(InstalledAppResolver::normalizeLabel) }
    private val defaultAliasCategories by lazy {
        InstalledAppResolver.DEFAULT_APP_ALIASES.mapNotNull { (alias, packages) ->
            val categories = packages.flatMap { packageCategories[it.lowercase(Locale.ROOT)].orEmpty() }.toSet()
            categories.takeIf(Set<AppCategory>::isNotEmpty)?.let {
                InstalledAppResolver.normalizeLabel(alias) to it
            }
        }.toMap()
    }

    private val keywords = mapOf(
        AppCategory.SHOPPING to setOf("shop", "shopping", "marketplace", "ecommerce", "tienda", "boutique", "loja"),
        AppCategory.LOCAL_LIFE to setOf("delivery", "takeaway", "takeout", "restaurant", "livraison", "lieferdienst", "restaurante"),
        AppCategory.TRAVEL_MAP to setOf("maps", "navigation", "travel", "transit", "taxi", "rideshare", "viajes", "viagens", "karten"),
        AppCategory.SOCIAL to setOf("chat", "messenger", "messaging", "social"),
        AppCategory.PAYMENT to setOf("wallet", "bank", "banking", "payments", "carteira", "billetera", "banque", "banco"),
        AppCategory.CONTENT to setOf("music", "podcast", "streaming", "video", "musik", "musica"),
        AppCategory.BROWSER to setOf("browser", "navegador", "navigateur"),
    )
    private val compactScriptKeywords = mapOf(
        AppCategory.SHOPPING to listOf("购物", "購物", "商城", "ショッピング", "쇼핑"),
        AppCategory.LOCAL_LIFE to listOf("外卖", "外賣", "点餐", "外送", "デリバリー", "배달"),
        AppCategory.TRAVEL_MAP to listOf("地图", "地圖", "导航", "導航", "地図", "지도", "여행", "タクシー"),
        AppCategory.SOCIAL to listOf("聊天", "社交", "メッセージ", "메신저"),
        AppCategory.PAYMENT to listOf("钱包", "錢包", "支付", "银行", "銀行", "決済", "은행", "지갑"),
        AppCategory.CONTENT to listOf("音乐", "音樂", "视频", "視頻", "音楽", "動画", "음악", "동영상"),
        AppCategory.BROWSER to listOf("浏览器", "瀏覽器", "ブラウザ", "브라우저"),
    )
    private val wordSeparator = Regex("[^\\p{L}\\p{N}]+")

    fun categories(packageName: String, label: String): Set<AppCategory> {
        val pkg = packageName.lowercase(Locale.ROOT)
        val name = InstalledAppResolver.normalizeLabel(label)
        return packageCategories[pkg] ?: labelCategories[name] ?: defaultAliasCategories[name] ?: run {
            val words = "$label $pkg".lowercase(Locale.ROOT).split(wordSeparator).toSet()
            AppCategory.entries.filterTo(linkedSetOf()) { category ->
                keywords.getValue(category).any(words::contains) ||
                    compactScriptKeywords.getValue(category).any(name::contains)
            }
        }
    }

    fun candidateLabels(regionCode: String): Map<String, String> = buildMap {
        val apps = appsByCategory.values.flatten()
        for (app in apps.filter { regionCode in it.regions } + apps.filter { it.regions.isEmpty() }) {
            for (pkg in app.packages) putIfAbsent(pkg, app.label)
        }
    }

    private fun index(keys: (App) -> List<String>): Map<String, Set<AppCategory>> {
        val categoriesByKey = mutableMapOf<String, MutableSet<AppCategory>>()
        for ((category, apps) in appsByCategory) {
            for (app in apps) {
                for (key in keys(app)) categoriesByKey.getOrPut(key, ::linkedSetOf).add(category)
            }
        }
        return categoriesByKey
    }
}
