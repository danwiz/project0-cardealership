package com.revature.service;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Base64;
import java.util.Map;

/**
 * Offline-only, provider-specific immutable PIN object protocol contracts.
 *
 * This class does not implement a storage adapter, sign HTTP requests, make
 * network calls, or prove retention/WORM. An independently operated witness
 * must bind the provider version/generation to the signed logical revision.
 */
public final class ImmutablePinObjectProtocol {
    private static final String BLOCKED = "immutable pin protocol unavailable";
    private static final int MAX_KEY_BYTES = 512;
    private static final int MAX_VERSION_CHARS = 1024;

    private ImmutablePinObjectProtocol() { }

    public enum Provider { AWS_S3, AZURE_BLOB, GOOGLE_CLOUD_STORAGE, CEPH_RGW }
    public enum Operation { CREATE_IF_ABSENT, READ_EXACT }
    public enum WriteDisposition {
        ACCEPTED_UNVERIFIED, PRECONDITION_FAILED_UNVERIFIED,
        UNKNOWN_COMMIT, DENIED
    }

    public static final class RequestPlan {
        private final Provider provider;
        private final Operation operation;
        private final String method;
        private final String objectName;
        private final long revision;
        private final String version;
        private final Map<String, String> headers;
        private final Map<String, String> query;

        private RequestPlan(Provider provider, Operation operation, String method,
                String objectName, long revision, String version,
                Map<String, String> headers, Map<String, String> query) {
            this.provider = provider;
            this.operation = operation;
            this.method = method;
            this.objectName = objectName;
            this.revision = revision;
            this.version = version;
            this.headers = Map.copyOf(headers);
            this.query = Map.copyOf(query);
        }

        public Provider provider() { return provider; }
        public Operation operation() { return operation; }
        public String method() { return method; }
        public String objectName() { return objectName; }
        public long revision() { return revision; }
        public String requiredVersion() { return version; }
        public Map<String, String> headers() { return headers; }
        public Map<String, String> query() { return query; }
    }

    /**
     * Represent only the mandatory create-only predicate of each service.
     * The returned object name encodes key+revision without path ambiguity.
     * Ceph is deliberately blocked until atomic conditional PUT is established
     * for the selected RGW release and topology.
     */
    public static RequestPlan planCreate(Provider provider, String canonicalKey,
            long revision) {
        Provider p = supported(provider);
        String name = objectName(canonicalKey, revision);
        switch (p) {
            case AWS_S3:
            case AZURE_BLOB:
                return new RequestPlan(p, Operation.CREATE_IF_ABSENT, "PUT", name,
                        revision, null, Map.of("If-None-Match", "*"), Map.of());
            case GOOGLE_CLOUD_STORAGE:
                return new RequestPlan(p, Operation.CREATE_IF_ABSENT, "POST", name,
                        revision, null, Map.of(), Map.of("ifGenerationMatch", "0"));
            default: throw blocked();
        }
    }

    /**
     * Check the outgoing transport envelope, not only the immutable plan.
     * It is the future adapter's responsibility to invoke this at its
     * authenticated send boundary; this method cannot inspect the wire.
     * Additional authorization/transport headers are permitted.
     */
    public static void requireCreateRequestBinding(RequestPlan plan, String method,
            String objectName, Map<String, String> headers,
            Map<String, String> query) {
        if (plan == null || plan.operation != Operation.CREATE_IF_ABSENT
                || !plan.method.equals(method) || !plan.objectName.equals(objectName)
                || headers == null || query == null
                || !containsAll(plan.headers, headers)
                || !containsAll(plan.query, query)) {
            throw blocked();
        }
    }

    /**
     * Require an independently witnessed non-latest version/generation.
     * A storage-side current-version lookup cannot establish historical
     * immutability, particularly after a delete marker or replacement.
     */
    public static RequestPlan planExactRead(Provider provider, String canonicalKey,
            long revision, String witnessedVersion) {
        Provider p = supported(provider);
        String name = objectName(canonicalKey, revision);
        String version = requireVersion(p, witnessedVersion);
        switch (p) {
            case AWS_S3:
                return new RequestPlan(p, Operation.READ_EXACT, "GET", name,
                        revision, version, Map.of(), Map.of("versionId", version));
            case AZURE_BLOB:
                return new RequestPlan(p, Operation.READ_EXACT, "GET", name,
                        revision, version, Map.of(), Map.of("versionid", version));
            case GOOGLE_CLOUD_STORAGE:
                return new RequestPlan(p, Operation.READ_EXACT, "GET", name,
                        revision, version, Map.of(), Map.of("generation", version));
            default: throw blocked();
        }
    }

    public static void requireExactReadRequestBinding(RequestPlan plan,
            String method, String objectName, Map<String, String> query) {
        if (plan == null || plan.operation != Operation.READ_EXACT
                || !plan.method.equals(method) || !plan.objectName.equals(objectName)
                || query == null || !containsAll(plan.query, query)) {
            throw blocked();
        }
    }

    /**
     * Response identity alone is NOT an authenticated signed-document read.
     * The caller must validate TLS/authenticity, the actual signed bytes,
     * the witnessed version identity and retention/administrative controls.
     */
    public static void requireExactReadBinding(RequestPlan plan,
            Provider respondingProvider, String returnedObjectName,
            String returnedVersion, boolean authenticatedProvider) {
        if (plan == null || plan.operation != Operation.READ_EXACT
                || !authenticatedProvider || plan.provider != respondingProvider
                || !plan.objectName.equals(returnedObjectName)
                || !plan.version.equals(returnedVersion)) {
            throw blocked();
        }
    }

    /**
     * A 2xx response or precondition failure never proves durable publication.
     * Lost acknowledgements and conflicts require independent exact readback.
     */
    public static WriteDisposition classifyWrite(Provider provider,
            int httpStatus, boolean responseReceived) {
        Provider p = supported(provider);
        if (!responseReceived) return WriteDisposition.UNKNOWN_COMMIT;
        if (httpStatus == 412) return WriteDisposition.PRECONDITION_FAILED_UNVERIFIED;
        if (httpStatus == 400 || httpStatus == 401 || httpStatus == 403)
            return WriteDisposition.DENIED;
        if ((p == Provider.AWS_S3 && httpStatus == 200)
                || (p == Provider.AZURE_BLOB && httpStatus == 201)
                || (p == Provider.GOOGLE_CLOUD_STORAGE
                    && (httpStatus == 200 || httpStatus == 201)))
            return WriteDisposition.ACCEPTED_UNVERIFIED;
        return WriteDisposition.UNKNOWN_COMMIT;
    }

    /** Unambiguous, reversible UTF-8 encoding; this is NOT secret redaction. */
    public static String objectName(String canonicalKey, long revision) {
        if (canonicalKey == null || canonicalKey.isEmpty() || revision <= 0
                || !Normalizer.isNormalized(canonicalKey, Normalizer.Form.NFC))
            throw blocked();
        for (int i = 0; i < canonicalKey.length(); i++)
            if (Character.isISOControl(canonicalKey.charAt(i))) throw blocked();

        byte[] bytes;
        try {
            ByteBuffer utf8 = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(canonicalKey));
            if (utf8.remaining() > MAX_KEY_BYTES) throw blocked();
            bytes = new byte[utf8.remaining()];
            utf8.get(bytes);
        } catch (CharacterCodingException invalid) {
            throw blocked();
        }
        return "pin/v1/" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(bytes) + "/revision/" + revision;
    }

    private static boolean containsAll(Map<String, String> expected,
            Map<String, String> actual) {
        for (Map.Entry<String, String> e : expected.entrySet()) {
            if (!e.getValue().equals(actual.get(e.getKey()))) return false;
        }
        return true;
    }

    private static Provider supported(Provider provider) {
        if (provider == null || provider == Provider.CEPH_RGW) throw blocked();
        return provider;
    }

    private static String requireVersion(Provider provider, String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_VERSION_CHARS
                || !value.trim().equals(value) || value.equalsIgnoreCase("latest")
                || value.equalsIgnoreCase("null") || value.equals("*"))
            throw blocked();
        for (int i = 0; i < value.length(); i++)
            if (Character.isISOControl(value.charAt(i))) throw blocked();
        if (provider == Provider.GOOGLE_CLOUD_STORAGE
                && (!value.matches("[1-9][0-9]*") || value.length() > 20))
            throw blocked();
        return value;
    }

    private static SecurityException blocked() {
        return new SecurityException(BLOCKED);
    }
}
