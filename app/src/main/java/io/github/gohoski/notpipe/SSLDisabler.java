package io.github.gohoski.notpipe;

import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Created by Gleb on 20.09.2025. */
class SSLDisabler {
    /** Disables SSL certificate checking for Http(s)URLConnection. */
    static void disableSSLCertificateChecking() {
        try {
            TrustManager[] trustAllCerts = new TrustManager[] {
                    new X509TrustManager() {
                        public X509Certificate[] getAcceptedIssuers() { return null; }
                        public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                        public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                    }
            };
            SSLContext sc;
            try {
                // "TLS" negotiates the best version available (TLS 1.2 on newer devices, TLS 1.0 on Gingerbread).
                sc = SSLContext.getInstance("TLS");
            } catch (Exception ignored) {
                sc = SSLContext.getInstance("TLSv1");
            }
            sc.init(null, trustAllCerts, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultHostnameVerifier(new HostnameVerifier() {
                public boolean verify(String hostname, SSLSession session) {
                    return true; // Allow all hostnames
                }
            });
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}