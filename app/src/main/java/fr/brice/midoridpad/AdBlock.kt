package fr.brice.midoridpad

/**
 * Bloqueur de pub/traçage maison : correspondance par suffixe de domaine.
 * Liste de domaines connus, compilée à la main (aucune liste tierce copiée).
 */
object AdBlock {

    private val blocked: Set<String> = """
        doubleclick.net googlesyndication.com googleadservices.com google-analytics.com
        googletagmanager.com googletagservices.com adservice.google.com pagead2.googlesyndication.com
        taboola.com outbrain.com criteo.com criteo.net amazon-adsystem.com ads.yahoo.com
        scorecardresearch.com quantserve.com quantcount.com chartbeat.com chartbeat.net
        facebook.net connect.facebook.net graph.facebook.com analytics.twitter.com
        ads-twitter.com static.ads-twitter.com bat.bing.com clarity.ms hotjar.com
        mouseflow.com fullstory.com mixpanel.com segment.io segment.com amplitude.com
        heap.io heapanalytics.com intercom.io intercomcdn.com drift.com driftt.com
        crisp.chat tawk.to livechatinc.com zendesk.com zdassets.com
        adnxs.com adsrvr.org adform.net adform.com smartadserver.com teads.tv
        teads.com pubmatic.com rubiconproject.com openx.net casalemedia.com
        indexww.com sharethrough.com triplelift.com yieldmo.com gumgum.com
        districtm.io sovrn.com sovrn.co lijit.com media.net contextual.media.net
        infolinks.com vibrantmedia.com kontera.com skimresources.com viglink.com
        awin1.com tradedoubler.com zanox.com affilinet.com tradetracker.net
        adcolony.com applovin.com chartboost.com vungle.com unityads.unity3d.com
        inmobi.com smaato.net mopub.com flurry.com onesignal.com pushwoosh.com
        branch.io app.link adjust.com appsflyer.com kochava.com singular.net
        crashlytics.com fabric.io sentry.io bugsnag.com rollbar.com loggly.com
        newrelic.com nr-data.net datadoghq.com dynatrace.com appdynamics.com
        optimizely.com vwo.com abtasty.com dynamicyield.com convert.com
        cookiebot.com onetrust.com trustarc.com quantcast.com consentmanager.net
        sourcepoint.com sp-prod.net didomi.io axeptio.eu tarteaucitron.io
        addthis.com sharethis.com addtoany.com disqus.com disquscdn.com
        gigya.com janrain.com loginradius.com auth0.com okta.com
        2mdn.net ad.doubleclick.net adclick.g.doubleclick.net stats.g.doubleclick.net
        ads.google.com adwords.google.com partner.googleadservices.com
        tpc.googlesyndication.com adservice.google.fr adservice.google.be
        adservice.google.ch adservice.google.ca adservice.google.co.uk
        adservice.google.de adservice.google.es adservice.google.it
        adsafeprotected.com moatads.com doubleverify.com integralads.com
        adsymptotic.com adzerk.net carbonads.com buysellads.com
        srv.buysellads.com ethicalads.io codefund.io
        popads.net popcash.net propellerads.com adsterra.com exoclick.com
        juicyads.com trafficjunky.net hilltopads.net clickadu.com
        mgid.com content.ad revcontent.com newsmaxfeednetwork.com
        plista.com plista.net nativo.com triplelift.net
        bluekai.com exelate.com krux.com lotame.com liveramp.com
        acxiom.com epsilon.com merkleinc.com adobe.com demdex.net
        everesttech.net mathtag.com turn.com dataxu.com thetradedesk.com
        bidswitch.net ipredictive.com w55c.net agkn.com rlcdn.com
        ads.linkedin.com snap.licdn.com px.ads.linkedin.com
        ads.pinterest.com analytics.pinterest.com tr.snapchat.com
        analytics.tiktok.com ads.tiktok.com business-api.tiktok.com
        ads.reddit.com redditstatic.com pixel.reddit.com
        c.bing.com bat.bing.net ads.microsoft.com
        yandex.ru mc.yandex.ru an.yandex.ru
        baidu.com hm.baidu.com pos.baidu.com
        """.trim().split(Regex("\\s+")).toSet()

    fun isBlocked(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        var h = host.lowercase()
        while (true) {
            if (h in blocked) return true
            val dot = h.indexOf('.')
            if (dot < 0) return false
            h = h.substring(dot + 1)
            if (!h.contains('.')) return h in blocked
        }
    }

    val domainCount: Int get() = blocked.size
}
