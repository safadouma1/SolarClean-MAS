package isi.iad.solarclean.llm;

import isi.iad.solarclean.model.EnvironmentProfile;
import isi.iad.solarclean.util.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Outil de <b>recherche d'information sur le Web</b> utilisé de façon autonome par les agents LLM.
 * <p>
 * Il interroge deux API publiques et gratuites d'Open-Meteo (sans clé) :
 * <ul>
 *   <li>prévision météo : température, vent, nébulosité, précipitations, neige, rayonnement solaire ;</li>
 *   <li>qualité de l'air (données CAMS) : <b>poussière</b> (µg/m³), épaisseur optique des aérosols, PM10.</li>
 * </ul>
 * Chaque environnement simulé est associé à un site réel comparable. Les données réelles ne pilotent
 * pas la simulation (qui reste reproductible) : elles servent au LLM à <b>confronter</b> la simulation au
 * terrain et à justifier ses recommandations (ex. poussière élevée à Ouarzazate -> seuil de nettoyage
 * plus bas). Sans accès Internet, l'outil renvoie une erreur explicite que le LLM doit prendre en compte.
 * <p>
 * Données : Open-Meteo.com (CC BY 4.0) et Copernicus Atmosphere Monitoring Service (CAMS).
 */
public final class WebWeather {

    private WebWeather() { }

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();

    /** Site réel associé à chaque environnement : {nom, latitude, longitude}. */
    public static Object[] siteFor(EnvironmentProfile env) {
        switch (env) {
            case DESERT: return new Object[]{"Ouarzazate, Maroc (désert, complexe solaire Noor)", 30.99, -6.86};
            case CSP: return new Object[]{"Noor Ouarzazate III, Maroc (centrale solaire à tour)", 30.99, -6.86};
            case COASTAL: return new Object[]{"Bizerte, Tunisie (littoral)", 37.27, 9.87};
            case URBAN: return new Object[]{"Tunis, Tunisie (toitures urbaines)", 36.81, 10.18};
            case SNOW: return new Object[]{"Alpes suisses, canton de Glaris (montagne enneigée)", 46.84, 8.98};
            case MOUNTAIN: return new Object[]{"Guizhou, Chine (relief montagneux, centrales en terrasses)", 26.60, 106.70};
            default: return new Object[]{"Ouarzazate, Maroc", 30.99, -6.86};
        }
    }

    /** Conditions réelles actuelles sur le site associé à l'environnement (ou erreur si hors ligne). */
    public static Map<String, Object> current(EnvironmentProfile env) {
        Object[] site = siteFor(env);
        double lat = (Double) site[1], lon = (Double) site[2];
        Map<String, Object> out = Json.obj("site", site[0], "source", "Open-Meteo (CC BY 4.0), CAMS",
                "units", "°C, km/h, %, mm, cm, W/m², µg/m³");
        try {
            Map<String, Object> w = get("https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                    + "&current=temperature_2m,wind_speed_10m,cloud_cover,precipitation,snowfall,shortwave_radiation");
            Map<String, Object> cur = Json.getObj(w, "current");
            cur.remove("interval");
            out.put("weather", cur);
        } catch (Exception e) {
            out.put("error", "service météo web indisponible (" + e.getClass().getSimpleName() + ")");
            return out;
        }
        try {
            Map<String, Object> a = get("https://air-quality-api.open-meteo.com/v1/air-quality?latitude=" + lat
                    + "&longitude=" + lon + "&current=dust,aerosol_optical_depth,pm10");
            Map<String, Object> cur = Json.getObj(a, "current");
            out.put("air", cur);
            double dust = Json.getDouble(cur, "dust", -1);
            if (dust >= 0) {
                out.put("dust_level", dust > 200 ? "très élevé" : dust > 60 ? "élevé" : dust > 20 ? "modéré" : "faible");
            }
        } catch (Exception e) {
            out.put("air_error", "service qualité de l'air indisponible");
        }
        return out;
    }

    private static Map<String, Object> get(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build();
        HttpResponse<String> r = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + r.statusCode());
        return Json.parseObject(r.body());
    }
}
