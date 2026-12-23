package kr.dartbatch.collector;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.StringJoiner;
import javax.net.ssl.HttpsURLConnection;

import static kr.dartbatch.collector.DartFailure.require;

@FunctionalInterface
interface DartTransport {
    enum Endpoint {
        CORPORATIONS("corpCode.xml", 32), LIST("list.json", 4), DOCUMENT("document.xml", 64);

        final String path;
        final int maximum;

        Endpoint(String path, int mib) {
            this.path = path;
            this.maximum = mib * 1024 * 1024;
        }
    }

    byte[] get(Endpoint endpoint, Map<String, String> query) throws IOException;

    static DartTransport https(String apiKey) {
        require(apiKey != null && apiKey.matches("[a-zA-Z0-9]{40}"), "INVALID_KEY");
        return (endpoint, query) -> {
            URI uri = request(endpoint, query, apiKey);
            var connection = (HttpsURLConnection) uri.toURL().openConnection();
            try {
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(90000);
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                checkStatus(connection.getResponseCode());
                require(connection.getContentLengthLong() <= endpoint.maximum, "RESPONSE_LIMIT");
                try (var stream = connection.getInputStream()) {
                    byte[] data = stream.readNBytes(endpoint.maximum + 1);
                    require(data.length <= endpoint.maximum, "RESPONSE_LIMIT");
                    return data;
                }
            } finally {
                connection.disconnect();
            }
        };
    }

    static URI request(Endpoint endpoint, Map<String, String> query, String key) {
        var params = new StringJoiner("&");
        params.add("crtfc_key=" + URLEncoder.encode(key, StandardCharsets.UTF_8));
        query.forEach((name, value) -> {
            require(name.matches("[a-z_]+") && !"crtfc_key".equals(name), "INVALID_PARAMETER");
            params.add(name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
        });
        return URI.create("https://opendart.fss.or.kr/api/" + endpoint.path + "?" + params);
    }

    static void checkStatus(int status) {
        if (status == 429) throw new DartFailure("RATE_LIMIT");
        if (status == 401 || status == 403) throw new DartFailure("HTTP_DENIED");
        if (status >= 500 && status < 600) throw new DartFailure("HTTP_SERVER");
        require(status == 200, "HTTP_REJECTED");
    }
}
