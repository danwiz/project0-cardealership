package com.revature.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import com.revature.service.ImmutablePinObjectProtocol;
import com.revature.service.ImmutablePinObjectProtocol.Operation;
import com.revature.service.ImmutablePinObjectProtocol.Provider;
import com.revature.service.ImmutablePinObjectProtocol.RequestPlan;
import com.revature.service.ImmutablePinObjectProtocol.WriteDisposition;
import com.revature.service.ImmutableSignedPinDocumentPublisher.ImmutableDocumentStore;

/**
 * Offline protocol contract tests: no SDK, network, credentials or cloud.
 * They do not establish actual provider immutability or WORM compliance.
 */
class ImmutablePinObjectProtocolTest {
    private static final String KEY = "tenant-a/archive/proof:committed";
    private static final String BLOCKED = "immutable pin protocol unavailable";

    @Test
    void awsAndAzureCreatePlansRequireImmutableIfNoneMatch() {
        for (Provider provider : new Provider[] { Provider.AWS_S3, Provider.AZURE_BLOB }) {
            RequestPlan request = ImmutablePinObjectProtocol.planCreate(provider, KEY, 5);
            assertEquals(provider, request.provider());
            assertEquals(Operation.CREATE_IF_ABSENT, request.operation());
            assertEquals("PUT", request.method());
            assertEquals(Map.of("If-None-Match", "*"), request.headers());
            assertTrue(request.query().isEmpty());
            assertThrows(UnsupportedOperationException.class,
                    () -> request.headers().remove("If-None-Match"));
            ImmutablePinObjectProtocol.requireCreateRequestBinding(
                    request, "PUT", request.objectName(), request.headers(), Map.of());
        }
    }

    @Test
    void missingAlteredOrWrongConditionalCreateEnvelopeIsDenied() {
        RequestPlan aws = ImmutablePinObjectProtocol.planCreate(Provider.AWS_S3, KEY, 5);
        Map<String, String> headers = new HashMap<>(aws.headers());
        headers.put("Authorization", "fixture");
        ImmutablePinObjectProtocol.requireCreateRequestBinding(
                aws, "PUT", aws.objectName(), headers, Map.of());

        headers.remove("If-None-Match");
        assertDenied(() -> ImmutablePinObjectProtocol.requireCreateRequestBinding(
                aws, "PUT", aws.objectName(), headers, Map.of()));
        headers.put("If-None-Match", "existing-etag");
        assertDenied(() -> ImmutablePinObjectProtocol.requireCreateRequestBinding(
                aws, "PUT", aws.objectName(), headers, Map.of()));
        assertDenied(() -> ImmutablePinObjectProtocol.requireCreateRequestBinding(
                aws, "POST", aws.objectName(), aws.headers(), Map.of()));
        assertDenied(() -> ImmutablePinObjectProtocol.requireCreateRequestBinding(
                aws, "PUT", "wrong-key", aws.headers(), Map.of()));
        assertDenied(() -> ImmutablePinObjectProtocol.requireCreateRequestBinding(
                null, "PUT", aws.objectName(), aws.headers(), Map.of()));
    }

    @Test
    void gcsCreateRequiresGenerationZeroAndCannotSilentlyBecomeOverwrite() {
        RequestPlan request = ImmutablePinObjectProtocol.planCreate(
                Provider.GOOGLE_CLOUD_STORAGE, KEY, 5);
        assertEquals("POST", request.method());
        assertEquals(Map.of("ifGenerationMatch", "0"), request.query());
        assertTrue(request.headers().isEmpty());
        assertThrows(UnsupportedOperationException.class,
                () -> request.query().remove("ifGenerationMatch"));
        ImmutablePinObjectProtocol.requireCreateRequestBinding(
                request, "POST", request.objectName(), Map.of(), request.query());
        assertDenied(() -> ImmutablePinObjectProtocol.requireCreateRequestBinding(
                request, "POST", request.objectName(), Map.of(), Map.of()));
        assertDenied(() -> ImmutablePinObjectProtocol.requireCreateRequestBinding(
                request, "POST", request.objectName(), Map.of(),
                Map.of("ifGenerationMatch", "1")));
    }

    @Test
    void exactReadsRequireProviderVersionAndRejectLatestAndUnqualifiedRequests() {
        for (Provider p : new Provider[] {
                Provider.AWS_S3, Provider.AZURE_BLOB, Provider.GOOGLE_CLOUD_STORAGE }) {
            String version = p == Provider.GOOGLE_CLOUD_STORAGE
                    ? "1700000000000000001" : "opaque-version-1";
            String field = p == Provider.AWS_S3 ? "versionId"
                    : p == Provider.AZURE_BLOB ? "versionid" : "generation";
            RequestPlan request = ImmutablePinObjectProtocol.planExactRead(p, KEY, 5,
                    version);
            assertEquals(Operation.READ_EXACT, request.operation());
            assertEquals("GET", request.method());
            assertEquals(Map.of(field, version), request.query());
            assertEquals(version, request.requiredVersion());
            assertEquals(5, request.revision());
            ImmutablePinObjectProtocol.requireExactReadRequestBinding(request,
                    "GET", request.objectName(), request.query());
            assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadRequestBinding(
                    request, "GET", request.objectName(), Map.of()));
            assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadRequestBinding(
                    request, "GET", request.objectName(), Map.of(field, "stale")));
            assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadRequestBinding(
                    request, "HEAD", request.objectName(), request.query()));
            assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(p, KEY, 5, null));
            assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(p, KEY, 5, ""));
            assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(p, KEY, 5, "*"));
            assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(p, KEY, 5, "latest"));
            assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(p, KEY, 5,
                    "opaque\r\nInjected: x"));
        }
        assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(
                Provider.GOOGLE_CLOUD_STORAGE, KEY, 5, "0"));
        assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(
                Provider.GOOGLE_CLOUD_STORAGE, KEY, 5, "not-a-generation"));
        assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(
                Provider.GOOGLE_CLOUD_STORAGE, KEY, 5, "00001"));
    }

    @Test
    void returnedIdentityMustMatchWitnessAndAuthenticatedProvider() {
        RequestPlan read = ImmutablePinObjectProtocol.planExactRead(
                Provider.AWS_S3, KEY, 5, "v1");
        ImmutablePinObjectProtocol.requireExactReadBinding(
                read, Provider.AWS_S3, read.objectName(), "v1", true);
        assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadBinding(
                read, Provider.AZURE_BLOB, read.objectName(), "v1", true));
        assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadBinding(
                read, Provider.AWS_S3, "wrong-object", "v1", true));
        assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadBinding(
                read, Provider.AWS_S3, read.objectName(), "v2", true));
        assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadBinding(
                read, Provider.AWS_S3, read.objectName(), null, true));
        assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadBinding(
                read, Provider.AWS_S3, read.objectName(), "v1", false));
        RequestPlan create = ImmutablePinObjectProtocol.planCreate(Provider.AWS_S3, KEY, 5);
        assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadBinding(
                create, Provider.AWS_S3, create.objectName(), "v1", true));
    }

    @Test
    void successfulConflictTimeoutAndLostAcknowledgementAreNotDurabilityProof() {
        assertEquals(WriteDisposition.ACCEPTED_UNVERIFIED,
                ImmutablePinObjectProtocol.classifyWrite(Provider.AWS_S3, 200, true));
        assertEquals(WriteDisposition.ACCEPTED_UNVERIFIED,
                ImmutablePinObjectProtocol.classifyWrite(Provider.AZURE_BLOB, 201, true));
        assertEquals(WriteDisposition.ACCEPTED_UNVERIFIED,
                ImmutablePinObjectProtocol.classifyWrite(
                        Provider.GOOGLE_CLOUD_STORAGE, 200, true));
        for (Provider p : new Provider[] {
                Provider.AWS_S3, Provider.AZURE_BLOB, Provider.GOOGLE_CLOUD_STORAGE }) {
            assertEquals(WriteDisposition.PRECONDITION_FAILED_UNVERIFIED,
                    ImmutablePinObjectProtocol.classifyWrite(p, 412, true));
            for (int status : new int[] { 409, 429, 500, 503 }) {
                assertEquals(WriteDisposition.UNKNOWN_COMMIT,
                        ImmutablePinObjectProtocol.classifyWrite(p, status, true));
            }
            assertEquals(WriteDisposition.UNKNOWN_COMMIT,
                    ImmutablePinObjectProtocol.classifyWrite(p, 200, false));
            assertEquals(WriteDisposition.DENIED,
                    ImmutablePinObjectProtocol.classifyWrite(p, 403, true));
        }
    }

    @Test
    void oldVersionCannotBeSubstitutedAfterSyntheticDeleteMarkerOrReplacement() {
        for (Provider p : new Provider[] {
                Provider.AWS_S3, Provider.AZURE_BLOB, Provider.GOOGLE_CLOUD_STORAGE }) {
            String oldVersion = p == Provider.GOOGLE_CLOUD_STORAGE ? "101" : "old";
            String substitute = p == Provider.GOOGLE_CLOUD_STORAGE ? "102" : "new";
            RequestPlan old = ImmutablePinObjectProtocol.planExactRead(p, KEY, 5,
                    oldVersion);
            RequestPlan create = ImmutablePinObjectProtocol.planCreate(p, KEY, 5);
            assertEquals(old.objectName(), create.objectName());
            // Having the same live key says nothing about historical custody.
            assertDenied(() -> ImmutablePinObjectProtocol.requireExactReadBinding(
                    old, p, create.objectName(), substitute, true));
            ImmutablePinObjectProtocol.requireExactReadBinding(
                    old, p, old.objectName(), oldVersion, true);
        }
    }

    @Test
    void logicalKeysCannotAliasAndMalformedUtf8FailsClosed() {
        String a = ImmutablePinObjectProtocol.objectName("tenant-a/x/5", 6);
        assertNotEquals(a, ImmutablePinObjectProtocol.objectName("tenant-a/x", 56));
        assertNotEquals(a, ImmutablePinObjectProtocol.objectName("tenant-a/x/5", 7));
        assertNotEquals(a, ImmutablePinObjectProtocol.objectName("tenant-b/x/5", 6));
        assertTrue(a.startsWith("pin/v1/"));
        assertFalse(a.contains("tenant-a"));
        assertEquals(a, ImmutablePinObjectProtocol.objectName("tenant-a/x/5", 6));
        assertTrue(Normalizer.isNormalized("\u00e9", Normalizer.Form.NFC));
        assertDenied(() -> ImmutablePinObjectProtocol.objectName("e\u0301", 1));
        assertDenied(() -> ImmutablePinObjectProtocol.objectName("bad\ud800", 1));
        assertDenied(() -> ImmutablePinObjectProtocol.objectName("bad\nkey", 1));
        assertDenied(() -> ImmutablePinObjectProtocol.objectName("x".repeat(513), 1));
        assertDenied(() -> ImmutablePinObjectProtocol.objectName("x", 0));
        assertDenied(() -> ImmutablePinObjectProtocol.objectName("", 1));
        assertDenied(() -> ImmutablePinObjectProtocol.objectName(null, 1));
    }

    @Test
    void cephAndNullProviderStayExplicitlyUnsupported() {
        assertDenied(() -> ImmutablePinObjectProtocol.planCreate(Provider.CEPH_RGW, KEY, 5));
        assertDenied(() -> ImmutablePinObjectProtocol.planExactRead(
                Provider.CEPH_RGW, KEY, 5, "v"));
        assertDenied(() -> ImmutablePinObjectProtocol.classifyWrite(
                Provider.CEPH_RGW, 200, true));
        assertDenied(() -> ImmutablePinObjectProtocol.planCreate(null, KEY, 5));
    }

    @Test
    void protocolPlannerIsNotAnOperationalStorageAdapter() {
        assertFalse(ImmutableDocumentStore.class.isAssignableFrom(
                ImmutablePinObjectProtocol.class));
    }

    private static void assertDenied(Executable action) {
        assertEquals(BLOCKED,
                assertThrows(SecurityException.class, action).getMessage());
    }
}
