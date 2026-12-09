package io.github.boulea7.photoportal.direct;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** A single origin-form HTTP request per connection; there is no filesystem or proxy handler. */
final class DirectHttp {
    static final class Failure extends IOException {
        final int status;
        Failure(int status, String code) {
            super(code);
            this.status = status;
        }
    }

    static JSONObject object(Object... fields) {
        JSONObject value = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) {
                Object item = fields[i + 1];
                value.put((String) fields[i], item == null ? JSONObject.NULL : item);
            }
        } catch (JSONException invalidValue) {
            throw new IllegalArgumentException(invalidValue);
        }
        return value;
    }

    static final class Reply {
        final int status;
        final String type;
        final byte[] data;

        Reply(int status, String type, byte[] data) {
            this.status = status;
            this.type = type;
            this.data = data;
        }

        static Reply json(int status, JSONObject value) {
            return new Reply(status, DirectAssets.JSON_TYPE, value.toString().getBytes(StandardCharsets.UTF_8));
        }

        static Reply phoneRedirect() {
            return new Reply(308, "text/plain", new byte[0]);
        }

        void write(OutputStream output, boolean head) throws IOException {
            String reason = switch (status) {
                case 200 -> "OK";
                case 201 -> "Created";
                case 202 -> "Accepted";
                case 204 -> "No Content";
                case 308 -> "Permanent Redirect";
                case 400 -> "Bad Request";
                case 403 -> "Forbidden";
                case 404 -> "Not Found";
                case 405 -> "Method Not Allowed";
                case 408 -> "Request Timeout";
                case 409 -> "Conflict";
                case 413 -> "Content Too Large";
                case 415 -> "Unsupported Media Type";
                case 417 -> "Expectation Failed";
                case 429 -> "Too Many Requests";
                case 431 -> "Request Header Fields Too Large";
                case 503 -> "Service Unavailable";
                default -> "Internal Server Error";
            };
            String headers = "HTTP/1.1 " + status + " " + reason + "\r\nConnection: close\r\n"
                    + "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\n"
                    + "Cross-Origin-Resource-Policy: same-origin\r\n"
                    + "Content-Security-Policy: default-src 'self'; style-src 'self' 'unsafe-inline'; "
                    + "img-src 'self' blob: data:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'\r\n"
                    + (status == 308 ? "Location: /phone/\r\n" : "")
                    + (status == 429 ? "Retry-After: 2\r\n" : "")
                    + "Content-Type: " + type + "\r\nContent-Length: " + data.length + "\r\n\r\n";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            if (!head && data.length > 0) output.write(data);
            output.flush();
        }
    }

    static final class Request {
        final String method, path;
        final Socket socket;
        final InputStream input;
        final Map<String, String> headers = new HashMap<>();
        final Map<String, String> query = new HashMap<>();
        final long contentLength;
        final boolean chunked;

        Request(Socket socket) throws IOException {
            this.socket = socket;
            this.input = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
            String[] request = line(input, 4096).split(" ", -1);
            if (request.length != 3 || !(request[2].equals("HTTP/1.1") || request[2].equals("HTTP/1.0"))
                    || !request[0].matches("[A-Z]{1,12}")) throw new Failure(400, "invalid_request");
            method = request[0];
            String target = request[1];
            if (!target.startsWith("/") || target.startsWith("//") || target.contains("#")) throw new Failure(400, "invalid_url");
            URI uri;
            try { uri = URI.create(target); }
            catch (IllegalArgumentException invalid) { throw new Failure(400, "invalid_url"); }
            path = uri.getRawPath();
            // Every public path and generated ID is ASCII; encoded separators and path traversal serve no route.
            if (path.contains("%") || path.contains("//") || path.contains("\\")
                    || !path.equals(uri.normalize().getRawPath())) throw new Failure(404, "not_found");
            if (uri.getRawQuery() != null) {
                for (String pair : uri.getRawQuery().split("&")) {
                    String[] fields = pair.split("=", 2);
                    if (query.put(fields[0], fields.length == 2 ? fields[1] : "") != null) throw new Failure(400, "invalid_parameter");
                }
            }
            int total = 0;
            for (int count = 0; ; count++) {
                String header = line(input, 8192);
                if (header.isEmpty()) break;
                total += header.length() + 2;
                if (total > 12 * 1024 || count >= 64) throw new Failure(431, "headers_too_large");
                int colon = header.indexOf(':');
                if (colon <= 0) throw new Failure(400, "invalid_header");
                String name = header.substring(0, colon).toLowerCase(Locale.ROOT);
                if (!name.matches("[a-z0-9!#$%&'*+.^_\u0060|~-]+")) throw new Failure(400, "invalid_header");
                String value = header.substring(colon + 1).trim();
                if (headers.put(name, value) != null) throw new Failure(400, "duplicate_header");
            }
            String length = headers.get("content-length"), transfer = headers.get("transfer-encoding");
            if (transfer != null && (length != null || !transfer.equalsIgnoreCase("chunked"))) throw new Failure(400, "invalid_framing");
            chunked = transfer != null;
            contentLength = length == null ? 0 : nonnegative(length, Long.MAX_VALUE, "invalid_length");
            String expect = headers.get("expect");
            if (expect != null && !expect.equalsIgnoreCase("100-continue")) throw new Failure(417, "invalid_expectation");
        }

        private static long nonnegative(String text, long max, String error) throws Failure {
            if (!text.matches("[0-9]{1,19}")) throw new Failure(400, error);
            try {
                long value = Long.parseLong(text);
                if (value <= max) return value;
            } catch (NumberFormatException ignored) {}
            throw new Failure(400, error);
        }

        long number(String key, long fallback, long max) throws Failure {
            String text = query.get(key);
            return text == null ? fallback : nonnegative(text, max, "invalid_parameter");
        }

        String mime() {
            return headers.getOrDefault("content-type", "").split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        }

        boolean isRead() {
            return method.equals("GET") || method.equals("HEAD");
        }

        void require(String wanted) throws Failure {
            if (!method.equals(wanted)) throw new Failure(405, "method_not_allowed");
        }

        void requireRead() throws Failure {
            if (!isRead()) throw new Failure(405, "method_not_allowed");
        }

        void noBody() throws Failure {
            if (chunked || contentLength != 0) throw new Failure(400, "unexpected_body");
        }

        JSONObject json() throws IOException {
            if (!mime().equals("application/json")) throw new Failure(415, "expected_json");
            byte[] body = body(4096);
            try {
                JSONTokener parser = new JSONTokener(new String(body, StandardCharsets.UTF_8));
                Object value = parser.nextValue();
                if (value instanceof JSONObject && parser.nextClean() == 0) return (JSONObject) value;
            } catch (JSONException ignored) {}
            throw new Failure(400, "invalid_json");
        }

        byte[] body(int limit) throws IOException {
            if (contentLength > limit) throw new Failure(413, "body_too_large");
            if (headers.containsKey("expect") && (chunked || contentLength > 0)) {
                socket.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
            }
            if (!chunked) {
                byte[] bytes = new byte[(int) contentLength];
                readFully(input, bytes, bytes.length);
                return bytes;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(limit, 16 * 1024));
            byte[] buffer = new byte[16 * 1024];
            int framing = 0;
            while (true) {
                String header = line(input, 512);
                framing += header.length() + 4;
                if (framing > 128 * 1024) throw new Failure(413, "chunk_framing_too_large");
                String hex = header.split(";", 2)[0];
                if (!hex.matches("[0-9a-fA-F]{1,15}")) throw new Failure(400, "invalid_chunk");
                long size = Long.parseLong(hex, 16);
                if (size > limit - bytes.size()) throw new Failure(413, "body_too_large");
                if (size == 0) break;
                while (size > 0) {
                    int block = (int) Math.min(size, buffer.length);
                    readFully(input, buffer, block);
                    bytes.write(buffer, 0, block);
                    size -= block;
                }
                if (input.read() != '\r' || input.read() != '\n') throw new Failure(400, "invalid_chunk");
            }
            // None of the clients use trailers. Limit legal trailers before releasing this connection.
            int trailers = 0;
            while (!line(input, 512).isEmpty()) {
                if (++trailers > 8) throw new Failure(400, "invalid_trailers");
            }
            return bytes.toByteArray();
        }
    }

    private static void readFully(InputStream input, byte[] target, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int n = input.read(target, offset, length - offset);
            if (n < 0) throw new Failure(400, "incomplete_body");
            offset += n;
        }
    }

    private static String line(InputStream input, int max) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        while (result.size() <= max) {
            int c = input.read();
            if (c < 0) throw new EOFException();
            if (c == '\r' && input.read() == '\n') return result.toString("US-ASCII");
            if (c != '\t' && (c < 32 || c > 126)) throw new Failure(400, "invalid_line");
            result.write(c);
        }
        throw new Failure(431, "line_too_long");
    }
}
