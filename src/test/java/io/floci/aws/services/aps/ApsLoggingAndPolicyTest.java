package io.floci.aws.services.aps;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.QueryLoggingConfiguration;
import io.floci.aws.services.aps.model.WorkspacePolicy;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Mockito;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApsLoggingAndPolicyTest {

    private static final String US_EAST_1 = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:/aws/vendedlogs/amp:*";
    private static final String OTHER_GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:other:*";
    private static final String MISSING_GROUP_ARN = "arn:aws:logs:us-east-1:000000000000:log-group:missing:*";

    /** The log groups the calling account has, as {@code <region>/<name>}. */
    private final Set<String> logGroups = new HashSet<>(Set.of("us-east-1//aws/vendedlogs/amp", "us-east-1/other"));
    private final Map<String, StorageBackend<String, ?>> backendsByFile = new HashMap<>();
    private ApsLoggingStore store;
    private ApsService service;
    private String workspaceId;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(invocation -> {
                    StorageBackend<String, ?> backend = AccountAwareStorageBackend.inMemory(ACCOUNT);
                    backendsByFile.put(invocation.getArgument(1), backend);
                    return backend;
                });
        store = new ApsLoggingStore(storageFactory);
        service = new ApsService(storageFactory, new RegionResolver(US_EAST_1, ACCOUNT),
                new ApsEndpointFormatter(false, null, "http://localhost:4566"),
                Mockito.mock(TlsCertificateManager.class), Mockito.mock(CortexAdminClient.class),
                () -> "http://floci.test:4566", store, (name, region) -> logGroups.contains(region + "/" + name));
        workspaceId = service.createWorkspace(US_EAST_1, null, null, null).getWorkspaceId();
    }

    @Test
    void aLoggingConfigurationToAnExistingLogGroupIsActiveAndDescribedAsCreated() {
        LoggingConfiguration created = service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, "t-1");

        assertEquals("ACTIVE", created.getStatus());
        assertNull(created.getStatusReason());
        LoggingConfiguration described = service.describeLoggingConfiguration(US_EAST_1, workspaceId);
        assertEquals(GROUP_ARN, described.getLogGroupArn());
        assertEquals(workspaceId, described.getWorkspaceId());
        assertEquals(described.getCreatedAt(), described.getModifiedAt());
    }

    @Test
    void aLogGroupTheAccountDoesNotHaveFailsTheCreationWithTheReason() {
        LoggingConfiguration created = service.createLoggingConfiguration(US_EAST_1, workspaceId, MISSING_GROUP_ARN,
                null);

        assertEquals("CREATION_FAILED", created.getStatus());
        assertEquals("Destination log group missing does not exist.", created.getStatusReason());
    }

    @Test
    void aLogGroupOfAnotherAccountOrOutsideItsRegionsPartitionIsNotTheAccountsOwn() {
        String otherAccount = "arn:aws:logs:us-east-1:111111111111:log-group:other:*";
        String wrongPartition = "arn:aws-cn:logs:us-east-1:000000000000:log-group:other:*";

        assertEquals("CREATION_FAILED",
                service.createLoggingConfiguration(US_EAST_1, workspaceId, otherAccount, null).getStatus());
        assertEquals("CREATION_FAILED", service.createQueryLoggingConfiguration(US_EAST_1, workspaceId,
                wrongPartition, 0, null).getStatus());
    }

    @Test
    void aRetryOfTheCreateAnswersTheConfigurationAndAnyOtherCreateIsRefused() {
        LoggingConfiguration created = service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, "t-1");

        assertEquals(created.getCreatedAt(),
                service.createLoggingConfiguration(US_EAST_1, workspaceId, OTHER_GROUP_ARN, "t-1").getCreatedAt());
        assertEquals(GROUP_ARN, service.describeLoggingConfiguration(US_EAST_1, workspaceId).getLogGroupArn());
        AwsException second = assertThrows(AwsException.class,
                () -> service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, "t-2"));
        assertEquals("ValidationException", second.getErrorCode());
        assertEquals(400, second.getHttpStatus());
        assertEquals("OTHER", second.getExtendedData().get("reason"));
        AwsException untokened = assertThrows(AwsException.class,
                () -> service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, null));
        assertEquals("ValidationException", untokened.getErrorCode());
    }

    @Test
    void anUpdateToAMissingLogGroupFailsAndOneToAnExistingGroupIsActiveAgain() {
        service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, null);

        LoggingConfiguration failed = service.updateLoggingConfiguration(US_EAST_1, workspaceId, MISSING_GROUP_ARN);
        assertEquals("UPDATE_FAILED", failed.getStatus());
        assertEquals("Destination log group missing does not exist.", failed.getStatusReason());

        LoggingConfiguration active = service.updateLoggingConfiguration(US_EAST_1, workspaceId, OTHER_GROUP_ARN);
        assertEquals("ACTIVE", active.getStatus());
        assertNull(active.getStatusReason());
        assertEquals(OTHER_GROUP_ARN, service.describeLoggingConfiguration(US_EAST_1, workspaceId).getLogGroupArn());
    }

    // Catches: an update that changes the stored configuration in place, which the log shipper reads without the
    // service's lock, so it could send to the new destination before the destination is checked.
    @Test
    void anUpdateStoresANewConfigurationAndLeavesTheOneReadBeforeItAsItWas() {
        service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, null);
        service.createQueryLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, 1, null);
        LoggingConfiguration read = store.loggingOf(ACCOUNT, workspaceId).orElseThrow();
        QueryLoggingConfiguration readQuery = store.queryLoggingOf(ACCOUNT, workspaceId).orElseThrow();

        service.updateLoggingConfiguration(US_EAST_1, workspaceId, MISSING_GROUP_ARN);
        service.updateQueryLoggingConfiguration(US_EAST_1, workspaceId, MISSING_GROUP_ARN, 9);

        assertEquals(GROUP_ARN, read.getLogGroupArn());
        assertEquals("ACTIVE", read.getStatus());
        assertEquals(GROUP_ARN, readQuery.getLogGroupArn());
        assertEquals(1, readQuery.getQspThreshold());
        LoggingConfiguration updated = store.loggingOf(ACCOUNT, workspaceId).orElseThrow();
        assertEquals(MISSING_GROUP_ARN, updated.getLogGroupArn());
        assertEquals("UPDATE_FAILED", updated.getStatus());
        assertEquals(read.getCreatedAt(), updated.getCreatedAt());
    }

    @Test
    void aWorkspaceWithoutALoggingConfigurationHasNoneToDescribeUpdateOrDelete() {
        for (Runnable call : new Runnable[] {
            () -> service.describeLoggingConfiguration(US_EAST_1, workspaceId),
            () -> service.updateLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN),
            () -> service.deleteLoggingConfiguration(US_EAST_1, workspaceId, null),
            () -> service.describeQueryLoggingConfiguration(US_EAST_1, workspaceId),
            () -> service.updateQueryLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, 1),
            () -> service.deleteQueryLoggingConfiguration(US_EAST_1, workspaceId, null),
            () -> service.describeResourcePolicy(US_EAST_1, workspaceId),
            () -> service.deleteResourcePolicy(US_EAST_1, workspaceId, null, null)}) {
            AwsException missing = assertThrows(AwsException.class, call::run);
            assertEquals("ResourceNotFoundException", missing.getErrorCode());
            assertEquals(404, missing.getHttpStatus());
        }
    }

    @Test
    void anUnknownWorkspaceHasNoConfigurationsOrPolicy() {
        for (Runnable call : new Runnable[] {
            () -> service.createLoggingConfiguration(US_EAST_1, "ws-unknown", GROUP_ARN, null),
            () -> service.createQueryLoggingConfiguration(US_EAST_1, "ws-unknown", GROUP_ARN, 0, null),
            () -> service.putResourcePolicy(US_EAST_1, "ws-unknown", "{}", null, null)}) {
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, call::run).getErrorCode());
        }
    }

    @Test
    void aDeletedLoggingConfigurationIsGone() {
        service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, null);

        service.deleteLoggingConfiguration(US_EAST_1, workspaceId, null);

        assertThrows(AwsException.class, () -> service.describeLoggingConfiguration(US_EAST_1, workspaceId));
        assertTrue(store.loggingOf(ACCOUNT, workspaceId).isEmpty());
    }

    @Test
    void aQueryLoggingConfigurationKeepsItsDestinationAndThreshold() {
        QueryLoggingConfiguration created = service.createQueryLoggingConfiguration(US_EAST_1, workspaceId,
                GROUP_ARN, 1000, "t-1");

        assertEquals("ACTIVE", created.getStatus());
        QueryLoggingConfiguration described = service.describeQueryLoggingConfiguration(US_EAST_1, workspaceId);
        assertEquals(GROUP_ARN, described.getLogGroupArn());
        assertEquals(1000, described.getQspThreshold());

        QueryLoggingConfiguration updated = service.updateQueryLoggingConfiguration(US_EAST_1, workspaceId,
                MISSING_GROUP_ARN, 5);
        assertEquals("UPDATE_FAILED", updated.getStatus());
        assertEquals(5, service.describeQueryLoggingConfiguration(US_EAST_1, workspaceId).getQspThreshold());
        assertEquals("ValidationException", assertThrows(AwsException.class, () -> service
                .createQueryLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, 0, "t-2")).getErrorCode());

        service.deleteQueryLoggingConfiguration(US_EAST_1, workspaceId, null);
        assertTrue(store.queryLoggingOf(ACCOUNT, workspaceId).isEmpty());
    }

    @Test
    void theStoreFindsAWorkspacesConfigurationsByAccountAndWorkspaceOnly() {
        service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, null);
        service.createQueryLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, 7, null);

        assertEquals(GROUP_ARN, store.loggingOf(ACCOUNT, workspaceId).orElseThrow().getLogGroupArn());
        assertEquals(7, store.queryLoggingOf(ACCOUNT, workspaceId).orElseThrow().getQspThreshold());
        assertTrue(store.loggingOf("111111111111", workspaceId).isEmpty());
        assertTrue(store.loggingOf(ACCOUNT, workspaceId.substring(1)).isEmpty());
    }

    @Test
    void eachPutGivesTheResourcePolicyANewRevision() {
        WorkspacePolicy first = service.putResourcePolicy(US_EAST_1, workspaceId, "{\"Version\":\"2012-10-17\"}",
                null, null);
        assertEquals("ACTIVE", first.getStatus());

        WorkspacePolicy second = service.putResourcePolicy(US_EAST_1, workspaceId, "{}", first.getRevisionId(), null);

        assertNotEquals(first.getRevisionId(), second.getRevisionId());
        WorkspacePolicy described = service.describeResourcePolicy(US_EAST_1, workspaceId);
        assertEquals("{}", described.getPolicyDocument());
        assertEquals(second.getRevisionId(), described.getRevisionId());
    }

    @Test
    void noPolicyIsTheRevisionOfAWorkspaceWithoutOne() {
        WorkspacePolicy created = service.putResourcePolicy(US_EAST_1, workspaceId, "{}", "NO_POLICY", null);

        AwsException again = assertThrows(AwsException.class,
                () -> service.putResourcePolicy(US_EAST_1, workspaceId, "{}", "NO_POLICY", null));
        assertEquals("ConflictException", again.getErrorCode());
        assertEquals(409, again.getHttpStatus());
        assertEquals(created.getRevisionId(), service.describeResourcePolicy(US_EAST_1, workspaceId).getRevisionId());
    }

    @Test
    void aStaleRevisionConflictsOnPutAndDeleteAndTheCurrentOneDeletes() {
        WorkspacePolicy first = service.putResourcePolicy(US_EAST_1, workspaceId, "{}", null, null);
        WorkspacePolicy second = service.putResourcePolicy(US_EAST_1, workspaceId, "{}", null, null);

        assertEquals("ConflictException", assertThrows(AwsException.class, () -> service
                .putResourcePolicy(US_EAST_1, workspaceId, "{}", first.getRevisionId(), null)).getErrorCode());
        assertEquals("ConflictException", assertThrows(AwsException.class, () -> service
                .deleteResourcePolicy(US_EAST_1, workspaceId, first.getRevisionId(), null)).getErrorCode());

        service.deleteResourcePolicy(US_EAST_1, workspaceId, second.getRevisionId(), null);
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.describeResourcePolicy(US_EAST_1, workspaceId)).getErrorCode());
        assertEquals("ConflictException", assertThrows(AwsException.class, () -> service
                .putResourcePolicy(US_EAST_1, workspaceId, "{}", second.getRevisionId(), null)).getErrorCode());
    }

    @Test
    void aRetriedPutAnswersTheRevisionItMadeAndItsTokenWithAnotherDocumentConflicts() {
        WorkspacePolicy put = service.putResourcePolicy(US_EAST_1, workspaceId, "{}", "NO_POLICY", "p-1");

        // The retry's NO_POLICY is stale by now: the put it repeats made the revision.
        WorkspacePolicy retried = service.putResourcePolicy(US_EAST_1, workspaceId, "{}", "NO_POLICY", "p-1");

        assertEquals(put.getRevisionId(), retried.getRevisionId());
        AwsException reused = assertThrows(AwsException.class, () -> service.putResourcePolicy(US_EAST_1,
                workspaceId, "{\"Statement\":[]}", "NO_POLICY", "p-1"));
        assertEquals("ConflictException", reused.getErrorCode());
        assertEquals(409, reused.getHttpStatus());
        assertNotEquals(put.getRevisionId(),
                service.putResourcePolicy(US_EAST_1, workspaceId, "{}", null, "p-2").getRevisionId());
    }

    @Test
    void aPolicyThatIsNotAJsonObjectIsRefused() {
        for (String document : new String[] {"not-json", "[]", "{\"Version\": \"2012-10-17\""}) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.putResourcePolicy(US_EAST_1, workspaceId, document, null, null), document);
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals("FIELD_VALIDATION_FAILED", refused.getExtendedData().get("reason"));
        }
        assertThrows(AwsException.class, () -> service.describeResourcePolicy(US_EAST_1, workspaceId));
    }

    // Catches: a retried delete answering ResourceNotFoundException for what the first one deleted, or deleting a
    // configuration made after it.
    @Test
    void aRetriedDeleteAnswersAsTheDeleteDidAndDeletesNothingMadeSince() {
        service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, null);
        service.createQueryLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, 0, null);
        WorkspacePolicy policy = service.putResourcePolicy(US_EAST_1, workspaceId, "{}", null, null);
        service.deleteLoggingConfiguration(US_EAST_1, workspaceId, "d-1");
        service.deleteQueryLoggingConfiguration(US_EAST_1, workspaceId, "d-1");
        service.deleteResourcePolicy(US_EAST_1, workspaceId, policy.getRevisionId(), "d-1");
        service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, null);

        service.deleteLoggingConfiguration(US_EAST_1, workspaceId, "d-1");
        service.deleteQueryLoggingConfiguration(US_EAST_1, workspaceId, "d-1");
        service.deleteResourcePolicy(US_EAST_1, workspaceId, policy.getRevisionId(), "d-1");

        assertEquals(GROUP_ARN, service.describeLoggingConfiguration(US_EAST_1, workspaceId).getLogGroupArn());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.deleteQueryLoggingConfiguration(US_EAST_1, workspaceId, "d-2")).getErrorCode());
        service.deleteLoggingConfiguration(US_EAST_1, workspaceId, "d-2");
        assertTrue(store.loggingOf(ACCOUNT, workspaceId).isEmpty());
    }

    @Test
    void deletingTheWorkspaceDeletesItsConfigurationsAndPolicy() {
        WorkspacePolicy deleted = service.putResourcePolicy(US_EAST_1, workspaceId, "{}", null, null);
        service.deleteResourcePolicy(US_EAST_1, workspaceId, deleted.getRevisionId(), "d-1");
        service.createLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, null);
        service.createQueryLoggingConfiguration(US_EAST_1, workspaceId, GROUP_ARN, 0, null);
        service.putResourcePolicy(US_EAST_1, workspaceId, "{}", null, null);

        service.deleteWorkspace(US_EAST_1, workspaceId);

        for (String file : new String[] {"aps-logging-configurations.json",
            "aps-query-logging-configurations.json", "aps-resource-policies.json", "aps-delete-receipts.json"}) {
            assertTrue(backendsByFile.get(file).scan(key -> true).isEmpty(), file);
        }
    }
}
