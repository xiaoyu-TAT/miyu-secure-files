"""专项验收器自测。合成 Surefire 报告仅在临时目录生成，不调用 Maven、数据库、模型或网络。"""
import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

import security_check as gate


# 独立于验收器维护可通过的最小夹具，避免从被测清单反向生成预期、误删检查后仍然全绿。
CASES = {
    "service.SearchWorkerReloadTests": [
        "pendingReviewRemainsVisibleDuringBackoffAndClosesOnlyOnExhaustion",
        "partialSnapshotStaysLocalEvenIfLastDocumentLoadsBeforeRouting",
        "unconfiguredBucketPreservesApprovalAndVectorsWithoutServingFragments",
        "unconfiguredBucketDoesNotBlockLocalQueueOrPermissionExpiry",
        "restoresApprovedVectorsAfterThreeBoundedLocalReadDelays",
        "fourthUnreadableReadRequiresExplicitRebuild",
        "missingCorruptAndFreshObjectsNeverEnterReloadBackoff",
        "waitingApprovalAndVectorJobsCannotBypassReloadDelay",
        "withdrawalExpiryAndReplacementRetireTheOldRetry",
    ],
    "search.CloudProvidersTests": [
        "managedProviderStopsWhenSupervisorDiesEvenWithKeysPresent",
        "supervisorExitDuringAuthorizationBlocksEveryTransport",
        "vectorsMustBeCompleteFiniteAndOrderedByTheirOriginalPositions",
        "unsafeTextAndStaleAuthorizationNeverReachAnyModel",
        "onlyTheOneTimeCallbackCanSupplyTheExactCitationList",
        "malformedOrUnsubstantiatedModelOutputCannotBecomeAnAnswer",
        "callbackWaitingForPermissionCannotSendAfterWorkflowAbandonsIt",
        "encryptedVectorsRequireTheOriginalVersionGenerationKeyAndExactLength",
    ],
    "security.DestructionFlowTests": [
        "receiptsAreBoundToTheOriginalApplicantOrDecisionMakerAndNeverReplay",
        "receiptScopesRejectMissingMixedOrDuplicateIdentifiers",
        "onlyOwnerCanRetrieveExactVersionAndFailuresNeverCountAsDownloads",
        "approvalRequiresIndependentDecisionAndStopsReadsBeforeAnyPhysicalDeletion",
    ],
    "security.DestructionCleanupTests": [
        "authorizationCommitsBeforeIndexThenStorageAndPartialFailureKeepsQuota",
        "deletionBeforeProgressCommitIsRecoveredWithoutSecondApproval",
        "sameVersionCountAndSizeCannotHideChangedHistoricalObject",
    ],
    "storage.DestructionStorageTests": [
        "onlyExactRegularObjectCanBeRemovedAndConfirmedAgain",
        "replacingRootWithLinkCannotChangeCleanupDestination",
    ],
    "search.engine.DocumentParserTests": [
        "utf8HasTraceableOrderedParagraphsAndSentenceOverlap",
        "neverKeepsSafeLookingPrefixWhenParseIsIncomplete",
        "onlyCompletePdfTextLayersSupplyPageAndParagraph",
        "docxCombinesRunsAndRejectsExternalOrAmbiguousParts",
        "xlsxCombinesSharedAndInlineTextWithoutExposingSheetNameOrEvaluatingFormulas",
        "pptxUsesDeclaredOrderInsteadOfPhysicalSlideNamesAndRefusesMissingPages",
    ],
    "search.engine.LocalIndexTests": [
        "unauthorizedDocumentsCannotAffectScoresOrCrowdOutAllowedResults",
        "localOnlyUsesTextWhileSemanticCanRecallWithoutSharedTerms",
        "literalKeywordsSurviveWhenOnlyFillersRemain",
        "queryUsesSynonymsAndLiteralTermsWithoutExposingLuceneSyntax",
        "failedBuildKeepsPreviousGenerationAndSuccessfulReplaceClearsOldTerms",
        "entireBatchIsVisibleEvenDuringConcurrentReplacement",
    ],
    "search.engine.RedactionTests": [
        "valuesAreRecognizedAfterNormalizationAndAreAbsentFromDisplay",
        "improperRequestsAndPrivateTopicsStayLocal",
        "ordinaryQuestionsMayEnterSubsequentPolicyChecks",
        "joinedMaskConcealsNumbersAndCredentialsSplitAcrossParagraphs",
        "chunkBoundaryCannotRevealEndOrBeginningOfSplitNumber",
    ],
    "search.engine.RetrievalComparisonTests": [
        "comparesSameReadableCorpusAndSameQuestionsWithAndWithoutVectors",
    ],
    "security.EffectiveDeadlineTests": [
        "retentionBoundsFileTimesAndDashboardWithoutChangingApproval",
        "invitationAndInspectionFollowRetentionWithoutExtendingTickets",
    ],
    "service.RoleChangeRaceTests": [
        "uploadRoleRemovedDuringScanRejectsPersistence",
        "roleChangeFirstBlocksCurrentAndHistoricalDownloads",
        "roleChangeFirstBlocksTrashAndFolderCreation",
        "roleChangeFirstBlocksManualAccessRequest",
        "readFirstFinishesBeforeRoleChange",
    ],
    "security.EnterpriseFlowTests": [
        "withdrawalDuringFailedAnswerCannotReportSearchedMissingGeneration",
        "mixedFolderAndTicketOnlyReaderCannotSendOrRetrieveOutsideTheirScope",
        "officeSearchRequiresBothPermissionsAndRechecksOnSourceLookup",
        "earlierRetentionEndsOnlyOverlongAiReviewsAndCannotReviveThem",
        "roleLossRetiresOnlyAffectedApprovalsAndQueuedRequestsBeforeAnImmediateRestore",
        "interruptedVectorJobIsRetiredWithoutAutomaticResend",
        "onlyApprovedOrdinaryScopeMayUseMaskedCloudAndVerifiedCitations",
        "providerReturningAfterLastGrantIsWithdrawnCannotDeliverAnything",
        "approvedButNotSentWorkCannotSurviveExpiryTrashAndSameVersionRestore",
        "recentAndOwnDecisionNeverConfuseAnotherReview",
        "localSearchRechecksCurrentReaderAndSourceAfterRebuildOrRevocation",
        "aiReviewIsSeparateAndLockedToFileVersionAndGeneration",
        "roleImpactRequiresTheExactPendingShareReviews",
        "removingTheLastShareGrantClearsClaimedTicketsOnce",
        "escalatingVersionEndsDirectAndInvitedAccessTogether",
        "confidentialInvitationRequiresIndependentApprovalAndStillChecksRecipient",
        "loweringNeedsReviewedSavedVersionAndRecordsReason",
        "rejectionWithdrawalConflictAndExpiryNeverIssueAnInvitation",
        "retentionBlocksAtDeadlineAndArchivesOnceEvenAfterTrash",
        "downloadsCombineThreeSourcesAndPreserveIndependentAlertHistory",
        "sensitiveThresholdUsesRollingTimeAndSeparatesAccounts",
        "delegatedApprovalCannotCrossARevocationOrAContentChange",
        "expiredFormsLosePasswordsExactlyOnceBeforeOrAfterARevision",
        "retentionDeadlineWhileCheckingPasswordCannotSpendAClaim",
        "sensitiveShareNeedsAReachableInboxAtSubmissionAndDecision",
        "exactFileReviewNumberLinksOnlyThisDecisionAndKeepsCommentsPrivate",
    ],
    "security.SessionAuthenticationTests": [
        "keepsFrameworkModeHealthOnly",
    ],
    "ai.classification.ContentClassifierTests": [
        "rejectsUnsupportedAndIncompleteInputsWithoutGuessingPublic",
        "appliesRuleFloorWithoutReportingNumbersOrInventingScores",
        "keepsStructuredChecksWhenModelIsUnavailable",
        "distinguishesWagesFromRecruitmentAndWinningPricesFromSealedBids",
        "choosesTheHighestSupportedLevelAcrossIndependentSignals",
        "retainsFourControlledFixtureLevels",
        "measuresRulesModelAndCombinationOnDisjointSyntheticGroups",
    ],
    "security.RolePolicyHttpTests": [
        "requiresSameOriginChallengeAndConsumesItBeforeCheckingCredentials",
        "usernameAndEmailResolveTheSameAccountAndRequireOneIdentifier",
        "protectsCookieOperationsAndRotatesRefreshCredentials"],
    "security.LoginCaptchasTests": ["expiryIncludesTheDeadlineAndRefreshesRemainIndependentAcrossTabs"],
    "security.IntegrityLifecycleTests": ["trashEndsPendingChecksBeforeRestore",
        "historicalRecheckRepairsOnlyBoundVersion", "measuresDigestWithoutBackfillingLegacyTasks"],
    "service.RevocationRaceTests": ["exhaustedTicketOnlyEndsWithCommittedReplacement",
        "revokeFirstDeniesWaitingDownload", "downloadFirstRetainsItsAuditedGrant",
        "slowPreviewDoesNotBlockAnotherFile", "independentInvitationSurvivesDirectRevoke"],
    "service.ShareCreationTests": ["shareChecksAuthorityAndVersionBeforeWriting",
        "sameOperationCreatesOnlyOneInvitationAndNeverReplaysLink", "filteredPagesMatchListingsAcrossOwnershipChanges"],
    "security.ContentSecurityTests": [
        "designatedNoticesArePrivateMinimalAndPaged",
        "requestNoticeTracksVersionSubmissionAndIndependentGrants",
        *[f"approvalReconfirmsChangedScope(String)[{i}]" for i in range(1, 4)],
        "approvalRequiresExplicitValidScopeButRejectionDoesNot",
        "shareConfirmationAndReceiptUseOnlyOwnOperation",
        "managesPersonalFoldersWithoutLeakingParentsOrNeighboringFiles",
        "enforcesMemberAccessSummaryContract",
        "verifiesEachContentRouteAndItsAuditBeforeAndAfterPermissionChanges",
        "followsOneApplicationFromUploadThroughRevocationAndAudit",
        "versionsKeepDirectRightsButRetireInvitationsAndPendingWork",
        "tracksExactPagesAndVersionForBothReadPaths",
        "restoresOnlyMissingViewAfterSeparateApprovalAndTracksBothSources",
        "independentGrantClosesOriginalAndKeepsInvitationIndependent",
        "exportsOnlyPermittedAuditColumnsWithAnIndependentCapability",
        "limitsAuditExportWithoutSilentlyTruncatingOrReturningAttachmentsOnFailure",
        *[f"staleIdentityCannotReadEvenOwnedContent(String)[{i}]" for i in range(1, 4)]],
    "service.FileWorkflowTests": [
        "noticeConsumptionAndAuditRollbackTogether",
        "remainingAccessShowsOnlyMyInvitations",
        "measuresCommittedRevocationsAndComparesHistoryReads",
        "verifiesAuthorizationExpiryRevocationAndAuditWithSyntheticFiles",
        "concurrentApproversCanIssueOnlyOneGrant",
        "approvalWaitsForCommittedReviewerChange",
        "concurrentUploadsCannotReserveTheSameQuota",
        "slowScanDoesNotBlockReplacementOrOverwriteWinner", "trashUsesOneInstantForGrantExpiry",
        "serializesWritersAndCleansUpRollback",
        "creatorKeepsOverlappingPermissionsButCannotRestoreSharesAfterAnAuthorityGap",
        "roleGrantChangesTakeEffectAndDoNotReviveOldShares",
        "removedMemberCannotReceiveInFlightAnswer",
        "unpublishedSourceDiscardsInFlightCitations",
        "clamAvBlocksTestMarkerWithoutChangingStorageOrVersion"],
    "security.ShareAuthorityTests": [
        "contiguousGrantsPreserveEarlierInvitations", "interruptedGrantsEndEarlierInvitations"],
    "security.IntervalCoverageTest": ["exhaustiveHistoriesMatchPointwiseReference"],
    "ai.campus.HutbKnowledgeServiceTests": [
        "cannotReturnASourceOutsideTheReadableSnapshots", "changedSourceStopsTheModelBeforePublicationRecheck"],
    "MySqlFoundationTests": ["versionsStorageEngineAndAuditPrivilegesMatchLocalDesign",
                             "writesApprovalAndAuditWithinOneRollbackableTransaction"],
    "service.ClassificationPolicyTests": [
        f"recordsOnlyTheConfirmedLevelAcrossFourSamples(Fixture)[{i}]" for i in range(1, 5)],
    "repository.WorkflowQueriesTests": ["bindsPunctuationAsTextAndRestrictsQueryOptions"],
    "storage.EncryptedStorageCoverageTests": ["emptyAndOversizedTextAreRefused(int)[1]",
                                              "emptyAndOversizedTextAreRefused(int)[2]"],
    "filter.ApiEventFilterTests": ["switchesDayAtMidnightAndLimitsColumns"],
    "ai.classification.LocalTextClassificationTests": ["acceptsOnlyOneCompleteBoundedLabel"],
}
HTTPS_CASES = {"security.SecurityTransportDrill": [
    "deliversOnlyThroughTrustedHttps", "demoAccountsAndSessionsKeepOnlyProtectedValues",
    "matchesDownloadResultsToBusinessAuditAcrossRevocation", "onlyConfiguredFixtureIdentifiersAreAccepted",
    "peopleProjectionExposesOnlyThreeRequiredFields"]}
TIMINGS = b"".join(
    f"MIYU_REVOKE {size} {shares} {i} 1 0 1 {shares} 1 1 1 1 1\n".encode()
    for size in (16, 128) for shares in (1, 12) for i in range(1, 6))
CLASSIFICATION = b"".join(
    f"MIYU_CLASSIFICATION {sample} UNAVAILABLE NONE {sample.split('_')[0]} 5\n".encode()
    for sample in ("PUBLIC_NOTICE", "INTERNAL_GUIDE", "CONFIDENTIAL_RECORD", "RESTRICTED_POLICY"))
WORKFLOW = "service.FileWorkflowTests"
CLASSIFIER = "service.ClassificationPolicyTests"


def suites(cases):
    """模拟 Surefire 的文件名、完整类名、方法签名、参数序号和套件统计。"""
    reports = {}
    for name, methods in cases.items():
        full = "com.miyu.backend." + name
        suite = ET.Element("testsuite", name=full, tests=str(len(methods)), errors="0", failures="0", skipped="0")
        for method in methods:
            ET.SubElement(suite, "testcase", classname=full, name=method)
        reports[name] = suite
    return reports


class SecurityCheckTests(unittest.TestCase):
    def verify(self, reports, *, transport=False, output=TIMINGS + CLASSIFICATION, code=0, model=False, stale=False):
        """只替换外部 Maven 调用。其余步骤都经过真实文件枚举、XML 解析和摘要生成。"""
        with tempfile.TemporaryDirectory() as folder:
            build = Path(folder)
            target = build / "target/surefire-reports"
            target.mkdir(parents=True)

            def publish():
                for key, suite in reports.items():
                    ET.ElementTree(suite).write(target / f"TEST-com.miyu.backend.{key}.xml", encoding="utf-8")

            def maven(*args, **kwargs):
                if not stale:
                    publish()
                return subprocess.CompletedProcess(args, code, stdout=output)

            if stale:
                publish()
            env = {"MIYU_ISOLATED_MODEL_DIRECTORY": "synthetic"} if model else {}
            with patch.object(gate.subprocess, "run", side_effect=maven), contextlib.redirect_stderr(io.StringIO()):
                return gate.verify(build, env, transport)

    def test_accepts_realistic_reports_without_copying_properties_or_output(self):
        reports = suites(CASES)
        ET.SubElement(reports[WORKFLOW], "system-out").text = "SYNTHETIC_PRIVATE"
        result = self.verify(reports)
        self.assertNotIn("SYNTHETIC_PRIVATE", json.dumps(result))
        self.assertEqual(result["tests"], sum(map(len, CASES.values())))
        self.assertEqual(result["tests"], sum(result["methods"].values()))
        self.assertEqual(len(result["revocationTimings"]), 4)
        self.assertEqual(len(result["classification"]), 4)
        self.assertEqual(self.verify(suites(HTTPS_CASES), transport=True)["tests"], 5)

    def test_critical_method_cannot_be_replaced_even_with_matching_counts(self):
        for key, methods in {**CASES, **HTTPS_CASES}.items():
            transport = key in HTTPS_CASES
            for index, method in enumerate(methods):
                with self.subTest(method=method), self.assertRaises(RuntimeError):
                    reports = suites(HTTPS_CASES if transport else CASES)
                    reports[key][index].set("name", "unrelatedTest")
                    self.verify(reports, transport=transport)

    def test_rejects_duplicate_or_missing_parameter_indexes_and_mixed_shapes(self):
        # 正常的三个索引和删除末尾参数后剩下的三个索引外形相同，仍须核对约定的四组样例。
        for new_name in [None, "recordsOnlyTheConfirmedLevelAcrossFourSamples(Fixture)[3]",
                         "recordsOnlyTheConfirmedLevelAcrossFourSamples(Fixture)[5]",
                         "recordsOnlyTheConfirmedLevelAcrossFourSamples",
                         "recordsOnlyTheConfirmedLevelAcrossFourSamples(int)[4]"]:
            with self.subTest(name=new_name), self.assertRaises(RuntimeError):
                reports = suites(CASES)
                suite = reports[CLASSIFIER]
                if new_name is None:
                    suite.remove(suite[-1])
                    suite.set("tests", "3")
                else:
                    suite[-1].set("name", new_name)
                self.verify(reports)

    def test_rejects_duplicate_normal_method(self):
        reports = suites(CASES)
        suite = reports[WORKFLOW]
        ET.SubElement(suite, "testcase", **suite[0].attrib)
        suite.set("tests", str(len(suite)))
        with self.assertRaises(RuntimeError):
            self.verify(reports)

    def test_rejects_inconsistent_suite_counts_and_wrong_identity(self):
        for field, value in (("tests", "0"), ("tests", "999"), ("failures", "1"), ("errors", "-1"),
                             ("skipped", None), ("tests", "invalid"), ("name", "other.FileWorkflowTests")):
            with self.subTest(field=field, value=value), self.assertRaises(RuntimeError):
                reports = suites(CASES)
                if value is None:
                    del reports[WORKFLOW].attrib[field]
                else:
                    reports[WORKFLOW].set(field, value)
                self.verify(reports)
        with self.assertRaises(RuntimeError):
            reports = suites(CASES)
            reports[WORKFLOW][0].set("classname", "other.FileWorkflowTests")
            self.verify(reports)
        with self.assertRaises(RuntimeError):
            reports = suites(CASES)
            reports.update(suites({"other.FileWorkflowTests": ["unrelatedTest"]}))
            self.verify(reports)

    def test_rejects_bad_case_even_if_suite_says_success(self):
        for tag in ("failure", "error", "skipped", "flakyFailure", "rerunError"):
            with self.subTest(tag=tag), self.assertRaises(RuntimeError):
                reports = suites(CASES)
                ET.SubElement(reports[WORKFLOW][0], tag)
                self.verify(reports)

    def test_rejects_stale_or_missing_reports_and_failed_maven(self):
        for options in (dict(stale=True), dict(code=1)):
            with self.subTest(options=options), self.assertRaises(RuntimeError):
                self.verify(suites(CASES), **options)
        with self.assertRaises(RuntimeError):
            self.verify({})
        with self.assertRaises(RuntimeError):
            self.verify({}, transport=True)

    def test_rejects_incomplete_or_contradictory_runtime_evidence(self):
        for output in (TIMINGS, CLASSIFICATION, TIMINGS + CLASSIFICATION + b"MIYU_REVOKE incomplete\n",
                       TIMINGS + CLASSIFICATION + b"MIYU_CLASSIFICATION incomplete\n",
                       TIMINGS.replace(b"16 1 2 ", b"16 1 1 ") + CLASSIFICATION,
                       TIMINGS + CLASSIFICATION.replace(b"NONE PUBLIC", b"NONE INTERNAL"),
                       TIMINGS + CLASSIFICATION.replace(b"NONE", b"PUBLIC")):
            with self.assertRaises(RuntimeError):
                self.verify(suites(CASES), output=output)
        with self.assertRaises(RuntimeError):
            self.verify(suites(CASES), model=True)
        # 允许真实建议与最终选择不同，两个状态均须有符合配置的证据。
        observed = CLASSIFICATION.replace(b"UNAVAILABLE NONE", b"AVAILABLE PUBLIC")
        self.assertEqual(self.verify(suites(CASES), output=TIMINGS + observed, model=True)
                         ["classification"][-1]["suggested"], "PUBLIC")


if __name__ == "__main__":
    unittest.main()
