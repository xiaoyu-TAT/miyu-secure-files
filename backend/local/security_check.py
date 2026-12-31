#!/usr/bin/env python3
"""本地专项验收入口。仅在一次性 MySQL、私有文件目录和随机 HTTPS 端口上运行。

先执行默认 Maven 测试（包括 MySQL 用例），再单独启动真实 HTTPS 测试。
输出只含源码指纹、计数、测试耗时和合成样例的枚举结果。原始报告可能带有环境信息，随临时副本一同回收。
"""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET

from recovery.drill import BACKEND, BASE, isolated_mysql, run


def load_selected(env, path, names):
    """只载入当前临时目录生成的指定项。应用和测试进程均不取得数据库 root 密码。"""
    for line in path.read_text().splitlines():
        key, value = line.split("=", 1)
        if key in names:
            env[key] = value
    if not names.issubset(env):
        raise RuntimeError("临时配置不完整")


def stage_classifier(root):
    """只复制固定的合成样例模型及本机执行器，供服务端与浏览器测试共用。

    root 为本轮临时目录。调用者负责回收，模型缺失会明确中止，避免落回固定模拟。
    """
    src = BACKEND / ".local/classification/miyu-zh-v1"
    dst = root / "model" / src.name
    if not (src / "miyu-classifier").is_file() or not (src / "model.mlmodelc").is_dir():
        raise RuntimeError("本机分类器尚未准备，未执行真实模型验证")
    dst.mkdir(parents=True)
    shutil.copy2(src / "miyu-classifier", dst)
    shutil.copytree(src / "model.mlmodelc", dst / "model.mlmodelc")
    return dst


def fingerprint(build):
    """按相对路径排序，用文件名和内容摘要标记本次源码，排除密钥、构建产物和测试输出。"""
    digest = hashlib.sha256()
    for path in [build / "pom.xml", *sorted((build / "src").rglob("*"))]:
        # Finder 会在浏览过的目录中生成布局或资源分叉文件。与仓库忽略规则一致，
        # 只排除这两类系统元数据，其余源文件、资源、迁移及测试仍全部计入。
        if path.is_file() and path.name != ".DS_Store" and not path.name.startswith("._"):
            digest.update(path.relative_to(build).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def revocation_timings(output):
    """仅接收整数组成的合成计时行。缺一组、重复轮次或读取次数不符均不生成证据。"""
    groups = []
    samples = [tuple(map(int, line.split()[1:])) for line in output.splitlines()
               if re.fullmatch(rb"MIYU_REVOKE(?: [0-9]+){12}", line)]
    if len(samples) != 20 or sum(line.startswith(b"MIYU_REVOKE") for line in output.splitlines()) != 20:
        raise RuntimeError("撤权计时记录不完整")
    labels = ("serviceNs", "innodbRowWaitMs", "lockQueryNs", "separateReads", "sharedReads",
              "separateHistoryNs", "sharedHistoryNs", "separateScanNs", "sharedScanNs")
    for rows in (16, 128):
        for shares in (1, 12):
            batch = [s for s in samples if s[:2] == (rows, shares)]
            if sorted(s[2] for s in batch) != list(range(1, 6)) or any(s[6:8] != (shares, 1) for s in batch):
                raise RuntimeError("撤权对照轮次或查询次数与预期不符")
            medians = {key: statistics.median(values) for key, values in zip(labels, zip(*(s[3:] for s in batch)))}
            groups.append(dict(historyRows=rows, activeShares=shares, samples=len(batch),
                               median=medians, totalRowWaitMs=sum(s[4] for s in batch)))
    return groups


# 按业务而非总数定义最低回归集合。方法名均为代码标识符，不包含测试输入。
# 新增普通测试无需修改清单。若拆分、重命名以下场景，应先核对断言，再同步更新清单与自测。
REGRESSION = {
    "reload": [
        "SearchWorkerReloadTests.pendingReviewRemainsVisibleDuringBackoffAndClosesOnlyOnExhaustion",
        "SearchWorkerReloadTests.partialSnapshotStaysLocalEvenIfLastDocumentLoadsBeforeRouting",
        "SearchWorkerReloadTests.unconfiguredBucketPreservesApprovalAndVectorsWithoutServingFragments",
        "SearchWorkerReloadTests.unconfiguredBucketDoesNotBlockLocalQueueOrPermissionExpiry",
        "SearchWorkerReloadTests.restoresApprovedVectorsAfterThreeBoundedLocalReadDelays",
        "SearchWorkerReloadTests.fourthUnreadableReadRequiresExplicitRebuild",
        "SearchWorkerReloadTests.missingCorruptAndFreshObjectsNeverEnterReloadBackoff",
        "SearchWorkerReloadTests.waitingApprovalAndVectorJobsCannotBypassReloadDelay",
        "SearchWorkerReloadTests.withdrawalExpiryAndReplacementRetireTheOldRetry",
    ],
    "provider": [
        "CloudProvidersTests.managedProviderStopsWhenSupervisorDiesEvenWithKeysPresent",
        "CloudProvidersTests.supervisorExitDuringAuthorizationBlocksEveryTransport",
        "CloudProvidersTests.vectorsMustBeCompleteFiniteAndOrderedByTheirOriginalPositions",
        "CloudProvidersTests.unsafeTextAndStaleAuthorizationNeverReachAnyModel",
        "CloudProvidersTests.onlyTheOneTimeCallbackCanSupplyTheExactCitationList",
        "CloudProvidersTests.malformedOrUnsubstantiatedModelOutputCannotBecomeAnAnswer",
        "CloudProvidersTests.callbackWaitingForPermissionCannotSendAfterWorkflowAbandonsIt",
        "CloudProvidersTests.encryptedVectorsRequireTheOriginalVersionGenerationKeyAndExactLength",
    ],
    "localSearch": [
        "DocumentParserTests.utf8HasTraceableOrderedParagraphsAndSentenceOverlap",
        "DocumentParserTests.neverKeepsSafeLookingPrefixWhenParseIsIncomplete",
        "DocumentParserTests.onlyCompletePdfTextLayersSupplyPageAndParagraph",
        "DocumentParserTests.docxCombinesRunsAndRejectsExternalOrAmbiguousParts",
        "DocumentParserTests.xlsxCombinesSharedAndInlineTextWithoutExposingSheetNameOrEvaluatingFormulas",
        "DocumentParserTests.pptxUsesDeclaredOrderInsteadOfPhysicalSlideNamesAndRefusesMissingPages",
        "LocalIndexTests.unauthorizedDocumentsCannotAffectScoresOrCrowdOutAllowedResults",
        "LocalIndexTests.localOnlyUsesTextWhileSemanticCanRecallWithoutSharedTerms",
        "LocalIndexTests.literalKeywordsSurviveWhenOnlyFillersRemain",
        "LocalIndexTests.queryUsesSynonymsAndLiteralTermsWithoutExposingLuceneSyntax",
        "LocalIndexTests.failedBuildKeepsPreviousGenerationAndSuccessfulReplaceClearsOldTerms",
        "LocalIndexTests.entireBatchIsVisibleEvenDuringConcurrentReplacement",
        "RedactionTests.valuesAreRecognizedAfterNormalizationAndAreAbsentFromDisplay",
        "RedactionTests.improperRequestsAndPrivateTopicsStayLocal",
        "RedactionTests.ordinaryQuestionsMayEnterSubsequentPolicyChecks",
        "RedactionTests.joinedMaskConcealsNumbersAndCredentialsSplitAcrossParagraphs",
        "RedactionTests.chunkBoundaryCannotRevealEndOrBeginningOfSplitNumber",
        "RetrievalComparisonTests.comparesSameReadableCorpusAndSameQuestionsWithAndWithoutVectors",
    ],
    "destruction": [
        "DestructionFlowTests.receiptsAreBoundToTheOriginalApplicantOrDecisionMakerAndNeverReplay",
        "DestructionFlowTests.receiptScopesRejectMissingMixedOrDuplicateIdentifiers",
        "DestructionFlowTests.onlyOwnerCanRetrieveExactVersionAndFailuresNeverCountAsDownloads",
        "DestructionFlowTests.approvalRequiresIndependentDecisionAndStopsReadsBeforeAnyPhysicalDeletion",
        "DestructionCleanupTests.authorizationCommitsBeforeIndexThenStorageAndPartialFailureKeepsQuota",
        "DestructionCleanupTests.deletionBeforeProgressCommitIsRecoveredWithoutSecondApproval",
        "DestructionCleanupTests.sameVersionCountAndSizeCannotHideChangedHistoricalObject",
        "DestructionStorageTests.onlyExactRegularObjectCanBeRemovedAndConfirmedAgain",
        "DestructionStorageTests.replacingRootWithLinkCannotChangeCleanupDestination",
    ],
    "deadlines": [
        "EffectiveDeadlineTests.retentionBoundsFileTimesAndDashboardWithoutChangingApproval",
        "EffectiveDeadlineTests.invitationAndInspectionFollowRetentionWithoutExtendingTickets",
    ],
    "roleChanges": [
        "RoleChangeRaceTests.uploadRoleRemovedDuringScanRejectsPersistence",
        "RoleChangeRaceTests.roleChangeFirstBlocksCurrentAndHistoricalDownloads",
        "RoleChangeRaceTests.roleChangeFirstBlocksTrashAndFolderCreation",
        "RoleChangeRaceTests.roleChangeFirstBlocksManualAccessRequest",
        "RoleChangeRaceTests.readFirstFinishesBeforeRoleChange",
    ],
    "enterprise": [
        "EnterpriseFlowTests.withdrawalDuringFailedAnswerCannotReportSearchedMissingGeneration",
        "EnterpriseFlowTests.mixedFolderAndTicketOnlyReaderCannotSendOrRetrieveOutsideTheirScope",
        "EnterpriseFlowTests.officeSearchRequiresBothPermissionsAndRechecksOnSourceLookup",
        "EnterpriseFlowTests.earlierRetentionEndsOnlyOverlongAiReviewsAndCannotReviveThem",
        "EnterpriseFlowTests.roleLossRetiresOnlyAffectedApprovalsAndQueuedRequestsBeforeAnImmediateRestore",
        "EnterpriseFlowTests.interruptedVectorJobIsRetiredWithoutAutomaticResend",
        "EnterpriseFlowTests.onlyApprovedOrdinaryScopeMayUseMaskedCloudAndVerifiedCitations",
        "EnterpriseFlowTests.providerReturningAfterLastGrantIsWithdrawnCannotDeliverAnything",
        "EnterpriseFlowTests.approvedButNotSentWorkCannotSurviveExpiryTrashAndSameVersionRestore",
        "EnterpriseFlowTests.recentAndOwnDecisionNeverConfuseAnotherReview",
        "EnterpriseFlowTests.localSearchRechecksCurrentReaderAndSourceAfterRebuildOrRevocation",
        "EnterpriseFlowTests.aiReviewIsSeparateAndLockedToFileVersionAndGeneration",
        "EnterpriseFlowTests.roleImpactRequiresTheExactPendingShareReviews",
        "EnterpriseFlowTests.removingTheLastShareGrantClearsClaimedTicketsOnce",
        "EnterpriseFlowTests.escalatingVersionEndsDirectAndInvitedAccessTogether",
        "EnterpriseFlowTests.confidentialInvitationRequiresIndependentApprovalAndStillChecksRecipient",
        "EnterpriseFlowTests.loweringNeedsReviewedSavedVersionAndRecordsReason",
        "EnterpriseFlowTests.rejectionWithdrawalConflictAndExpiryNeverIssueAnInvitation",
        "EnterpriseFlowTests.retentionBlocksAtDeadlineAndArchivesOnceEvenAfterTrash",
        "EnterpriseFlowTests.downloadsCombineThreeSourcesAndPreserveIndependentAlertHistory",
        "EnterpriseFlowTests.sensitiveThresholdUsesRollingTimeAndSeparatesAccounts",
        "EnterpriseFlowTests.delegatedApprovalCannotCrossARevocationOrAContentChange",
        "EnterpriseFlowTests.expiredFormsLosePasswordsExactlyOnceBeforeOrAfterARevision",
        "EnterpriseFlowTests.retentionDeadlineWhileCheckingPasswordCannotSpendAClaim",
        "EnterpriseFlowTests.sensitiveShareNeedsAReachableInboxAtSubmissionAndDecision",
        "EnterpriseFlowTests.exactFileReviewNumberLinksOnlyThisDecisionAndKeepsCommentsPrivate",
        "SessionAuthenticationTests.keepsFrameworkModeHealthOnly",
        "ContentClassifierTests.rejectsUnsupportedAndIncompleteInputsWithoutGuessingPublic",
        "ContentClassifierTests.appliesRuleFloorWithoutReportingNumbersOrInventingScores",
        "ContentClassifierTests.keepsStructuredChecksWhenModelIsUnavailable",
        "ContentClassifierTests.distinguishesWagesFromRecruitmentAndWinningPricesFromSealedBids",
        "ContentClassifierTests.choosesTheHighestSupportedLevelAcrossIndependentSignals",
        "ContentClassifierTests.retainsFourControlledFixtureLevels",
        "ContentClassifierTests.measuresRulesModelAndCombinationOnDisjointSyntheticGroups",
    ],
    "captcha": ["RolePolicyHttpTests.requiresSameOriginChallengeAndConsumesItBeforeCheckingCredentials",
                "RolePolicyHttpTests.usernameAndEmailResolveTheSameAccountAndRequireOneIdentifier",
                "LoginCaptchasTests.expiryIncludesTheDeadlineAndRefreshesRemainIndependentAcrossTabs"],
    "renewal": ["RolePolicyHttpTests.protectsCookieOperationsAndRotatesRefreshCredentials"],
    "personalFolder": ["ContentSecurityTests.managesPersonalFoldersWithoutLeakingParentsOrNeighboringFiles"],
    "accessSummary": ["FileWorkflowTests.remainingAccessShowsOnlyMyInvitations",
                      "ContentSecurityTests.enforcesMemberAccessSummaryContract"],
    "contentRead": ["ContentSecurityTests.verifiesEachContentRouteAndItsAuditBeforeAndAfterPermissionChanges",
                    "ContentSecurityTests.followsOneApplicationFromUploadThroughRevocationAndAudit",
                    "ContentSecurityTests.tracksExactPagesAndVersionForBothReadPaths",
                    "ContentSecurityTests.staleIdentityCannotReadEvenOwnedContent",
                    "ContentSecurityTests.restoresOnlyMissingViewAfterSeparateApprovalAndTracksBothSources",
                    "FileWorkflowTests.verifiesAuthorizationExpiryRevocationAndAuditWithSyntheticFiles"],
    "handover": ["ContentSecurityTests.designatedNoticesArePrivateMinimalAndPaged",
                 "ContentSecurityTests.requestNoticeTracksVersionSubmissionAndIndependentGrants",
                 "FileWorkflowTests.noticeConsumptionAndAuditRollbackTogether"],
    "approval": ["FileWorkflowTests.concurrentApproversCanIssueOnlyOneGrant",
                 "FileWorkflowTests.approvalWaitsForCommittedReviewerChange",
                 "ContentSecurityTests.approvalReconfirmsChangedScope",
                 "ContentSecurityTests.approvalRequiresExplicitValidScopeButRejectionDoesNot"],
    "integrity": ["IntegrityLifecycleTests.trashEndsPendingChecksBeforeRestore",
                  "IntegrityLifecycleTests.historicalRecheckRepairsOnlyBoundVersion",
                  "IntegrityLifecycleTests.measuresDigestWithoutBackfillingLegacyTasks"],
    "quota": ["FileWorkflowTests.concurrentUploadsCannotReserveTheSameQuota",
              "FileWorkflowTests.slowScanDoesNotBlockReplacementOrOverwriteWinner",
              "FileWorkflowTests.trashUsesOneInstantForGrantExpiry",
              "FileWorkflowTests.serializesWritersAndCleansUpRollback"],
    "audit": ["MySqlFoundationTests.versionsStorageEngineAndAuditPrivilegesMatchLocalDesign",
              "MySqlFoundationTests.writesApprovalAndAuditWithinOneRollbackableTransaction",
              "ContentSecurityTests.exportsOnlyPermittedAuditColumnsWithAnIndependentCapability",
              "ContentSecurityTests.limitsAuditExportWithoutSilentlyTruncatingOrReturningAttachmentsOnFailure",
              "ApiEventFilterTests.switchesDayAtMidnightAndLimitsColumns",
              "WorkflowQueriesTests.bindsPunctuationAsTextAndRestrictsQueryOptions"],
    "revocation": ["RevocationRaceTests.exhaustedTicketOnlyEndsWithCommittedReplacement",
                   "RevocationRaceTests.revokeFirstDeniesWaitingDownload",
                   "RevocationRaceTests.downloadFirstRetainsItsAuditedGrant",
                   "RevocationRaceTests.slowPreviewDoesNotBlockAnotherFile",
                   "RevocationRaceTests.independentInvitationSurvivesDirectRevoke",
                   "FileWorkflowTests.measuresCommittedRevocationsAndComparesHistoryReads",
                   "ShareAuthorityTests.contiguousGrantsPreserveEarlierInvitations",
                   "ShareAuthorityTests.interruptedGrantsEndEarlierInvitations",
                   "IntervalCoverageTest.exhaustiveHistoriesMatchPointwiseReference"],
    "sharing": ["ContentSecurityTests.shareConfirmationAndReceiptUseOnlyOwnOperation",
                "ShareCreationTests.shareChecksAuthorityAndVersionBeforeWriting",
                "ShareCreationTests.sameOperationCreatesOnlyOneInvitationAndNeverReplaysLink",
                "ShareCreationTests.filteredPagesMatchListingsAcrossOwnershipChanges",
                "FileWorkflowTests.creatorKeepsOverlappingPermissionsButCannotRestoreSharesAfterAnAuthorityGap",
                "FileWorkflowTests.roleGrantChangesTakeEffectAndDoNotReviveOldShares",
                "ContentSecurityTests.versionsKeepDirectRightsButRetireInvitationsAndPendingWork",
                "ContentSecurityTests.independentGrantClosesOriginalAndKeepsInvitationIndependent"],
    "knowledge": ["FileWorkflowTests.removedMemberCannotReceiveInFlightAnswer",
                  "FileWorkflowTests.unpublishedSourceDiscardsInFlightCitations",
                  "HutbKnowledgeServiceTests.cannotReturnASourceOutsideTheReadableSnapshots",
                  "HutbKnowledgeServiceTests.changedSourceStopsTheModelBeforePublicationRecheck"],
    "upload": ["FileWorkflowTests.clamAvBlocksTestMarkerWithoutChangingStorageOrVersion",
               "EncryptedStorageCoverageTests.emptyAndOversizedTextAreRefused",
               "ClassificationPolicyTests.recordsOnlyTheConfirmedLevelAcrossFourSamples",
               "LocalTextClassificationTests.acceptsOnlyOneCompleteBoundedLabel"],
}
TRANSPORT = {"https": [
    "SecurityTransportDrill.deliversOnlyThroughTrustedHttps",
    "SecurityTransportDrill.demoAccountsAndSessionsKeepOnlyProtectedValues",
    "SecurityTransportDrill.matchesDownloadResultsToBusinessAuditAcrossRevocation",
    "SecurityTransportDrill.onlyConfiguredFixtureIdentifiersAreAccepted",
    "SecurityTransportDrill.peopleProjectionExposesOnlyThreeRequiredFields"]}
# 同名短类不能在其他包替代必测类。公开摘要继续使用短名，实际核对完整包名。
PACKAGES = {
    "search": ("CloudProvidersTests",),
    "search.engine": ("DocumentParserTests", "LocalIndexTests", "RedactionTests", "RetrievalComparisonTests",),
    "security": ("DestructionFlowTests", "DestructionCleanupTests", "EffectiveDeadlineTests", "EnterpriseFlowTests", "SessionAuthenticationTests", "RolePolicyHttpTests", "LoginCaptchasTests", "ContentSecurityTests", "ShareAuthorityTests",
                 "IntervalCoverageTest", "SecurityTransportDrill", "IntegrityLifecycleTests"),
    "service": ("SearchWorkerReloadTests", "RoleChangeRaceTests", "FileWorkflowTests", "ClassificationPolicyTests", "ShareCreationTests", "RevocationRaceTests"),
    "ai.campus": ("HutbKnowledgeServiceTests",), "ai.classification": ("LocalTextClassificationTests", "ContentClassifierTests"),
    "repository": ("WorkflowQueriesTests",), "filter": ("ApiEventFilterTests",),
    "storage": ("DestructionStorageTests", "EncryptedStorageCoverageTests",), "": ("MySqlFoundationTests",),
}
REQUIRED_CLASSES = {name: "com.miyu.backend." + (package + "." if package else "") + name
                    for package, names in PACKAGES.items() for name in names}
# 对仍使用参数化形式的必测方法逐个验序号，并锁定应有次数，防止最后一项消失而未察觉。
PARAMETER_COUNTS = {
    "ContentSecurityTests.approvalReconfirmsChangedScope": 3,
    "ContentSecurityTests.staleIdentityCannotReadEvenOwnedContent": 3,
    "ClassificationPolicyTests.recordsOnlyTheConfirmedLevelAcrossFourSamples": 4,
    "EncryptedStorageCoverageTests.emptyAndOversizedTextAreRefused": 2,
}


def functional_checks(methods, transport=False):
    """只把本次实际执行且次数符合预期的场景写入验收摘要，避免同类中的无关测试补位。"""
    checks = TRANSPORT if transport else REGRESSION
    for names in checks.values():
        for name in names:
            if methods.get(name) != PARAMETER_COUNTS.get(name, 1):
                raise RuntimeError(f"缺少必要回归或执行次数不符：{name}")
    return checks


def read_suite(report, transport):
    """核对 Surefire 文件名、类身份、成功状态和逐条执行明细。错误不得回显 XML、参数或异常正文。"""
    try:
        suite = ET.parse(report).getroot()
    except ET.ParseError:
        raise RuntimeError("Surefire 报告格式错误") from None
    full = suite.get("name", "")
    name = full.rsplit(".", 1)[-1]
    if (suite.tag != "testsuite" or not re.fullmatch(r"com\.miyu\.backend\.(?:\w+\.)*\w+", full)
            or report.name != f"TEST-{full}.xml" or full != REQUIRED_CLASSES.get(name, full)
            or transport != (name == "SecurityTransportDrill")):
        raise RuntimeError("Surefire 报告的文件名、测试类或阶段不一致")
    cases = suite.findall("testcase")
    if (not cases or suite.get("tests") != str(len(cases))
            or any(suite.get(field) != "0" for field in ("failures", "errors", "skipped"))):
        raise RuntimeError("Surefire 套件为空、计数不一致或存在失败、错误、跳过")

    # JUnit 参数用例在 Surefire 中通常写成 方法名(参数类型)[序号]。仅保留方法标识和次数，
    # 序号只证明执行位置不同。成员移除、资料下架等语义不同的分支由独立具名方法证明。
    indexes, signatures = {}, {}
    for case in cases:
        if (case.get("classname") != full
                or any(child.tag not in {"system-out", "system-err", "properties"} for child in case)):
            raise RuntimeError("Surefire 用例归属异常或存在未通过的执行记录")
        match = re.fullmatch(r"([A-Za-z_]\w*)(\([A-Za-z0-9_.$, ]*\))?(?:\[([1-9][0-9]{0,5})\])?",
                             case.get("name", ""), re.ASCII)
        if not match:
            raise RuntimeError("无法核对 Surefire 测试方法或参数序号")
        method, signature, index = match.groups()
        key = name + "." + method
        position = int(index) if index else 0
        seen = indexes.setdefault(key, set())
        if position in seen or signatures.setdefault(key, signature) != signature:
            raise RuntimeError("Surefire 用例重复或方法签名矛盾")
        seen.add(position)
    for key, seen in indexes.items():
        if seen != {0} and seen != set(range(1, len(seen) + 1)):
            raise RuntimeError("参数化回归序号不完整或混入普通用例")
    return name, len(cases), {key: len(seen) for key, seen in indexes.items()}


def verify(build, env, transport=False):
    """在临时副本运行普通回归或真实 HTTPS 专项。仅消费本轮报告，两个阶段不可互相补位。"""
    folder = build / "target/surefire-reports"
    # 第二轮共享构建目录，只允许留有上一轮普通测试报告。任何旧的同阶段文件都不能充当新证据。
    if any(not transport or p.name.endswith(".SecurityTransportDrill.xml") for p in folder.glob("TEST-*.xml")):
        raise RuntimeError("执行前发现同阶段的旧测试报告")
    options = ["-Dtest=SecurityTransportDrill"] if transport else []
    start = time.monotonic()
    result = subprocess.run(["mvn", "-o", "-B", "-ntp", "-DargLine=-Djava.awt.headless=true", *options, "test"],
                            cwd=build, env=env, capture_output=True, timeout=240)
    if result.returncode:
        raise RuntimeError("Maven 专项验收失败，请核对 Java 21、离线依赖和测试环境")
    classes, methods = {}, {}
    for report in sorted(folder.glob("TEST-*.xml")):
        if transport and not report.name.endswith(".SecurityTransportDrill.xml"):
            continue
        name, count, entries = read_suite(report, transport)
        if name in classes:
            raise RuntimeError("测试类短名重复，不能合并验收记录")
        classes[name] = count
        methods.update(entries)
    checks = functional_checks(methods, transport)
    total = sum(classes.values())
    print("真实 HTTPS" if transport else "后端回归", "共 %d 项，失败 0，错误 0，跳过 0" % total, file=sys.stderr)
    summary = dict(tests=total, failures=0, errors=0, skipped=0, suites=classes, methods=methods,
                   functionalChecks=checks, seconds=round(time.monotonic() - start, 3))
    if not transport:
        summary["revocationTimings"] = revocation_timings(result.stdout)
        # 此处只接收专项测试发出的合成样例、密级和时间。既不保留模型原始输出，也不解析合成正文。
        pattern = (rb"^MIYU_CLASSIFICATION (PUBLIC_NOTICE|INTERNAL_GUIDE|CONFIDENTIAL_RECORD|RESTRICTED_POLICY) "
                   rb"(AVAILABLE|UNAVAILABLE) (NONE|PUBLIC|INTERNAL|CONFIDENTIAL|RESTRICTED) "
                   rb"(PUBLIC|INTERNAL|CONFIDENTIAL|RESTRICTED) ([0-9]+)$")
        rows = re.findall(pattern, result.stdout, re.MULTILINE)
        expected = b"AVAILABLE" if "MIYU_ISOLATED_MODEL_DIRECTORY" in env else b"UNAVAILABLE"
        # 确认等级由四组固定夹具决定。模型建议允许与最终选择不同，缺席时不可声称给出了建议。
        if (sum(line.startswith(b"MIYU_CLASSIFICATION") for line in result.stdout.splitlines()) != 4
                or len(rows) != 4 or len({r[0] for r in rows}) != 4
                or any(status != expected or (level == b"NONE") != (status == b"UNAVAILABLE")
                       or chosen != sample.split(b"_")[0] for sample, status, level, chosen, _ in rows)):
            raise RuntimeError("分级样例或推理来源与本次配置不符")
        summary["classification"] = [
            dict(sample=sample.decode(), status=status.decode(), suggested=None if level == b"NONE" else level.decode(),
                 confirmed=chosen.decode(), serviceMicros=int(duration)) for sample, status, level, chosen, duration in rows]
    return summary


# 隔离源码、数据库和证书，依次验证数据层与真实传输层，最终只返回脱敏计数和源码指纹。
def check(root, with_model=False):
    build, state, certs = root / "backend", root / "db", root / "https"
    build.mkdir()
    shutil.copy(BACKEND / "pom.xml", build)
    shutil.copytree(BACKEND / "src", build / "src")
    summary = {"backendSha256": fingerprint(build),
               "startedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")}
    print("后端源码 SHA-256", summary["backendSha256"], file=sys.stderr)
    with isolated_mysql(state) as (mysql, port):
        summary["mysql"] = mysql("mysql", "-NBe", "SELECT VERSION()").decode().strip()
        env = dict(BASE, MIYU_TEST_MYSQL="true", MIYU_DB_PORT=port,
                   MIYU_FILE_STORAGE_DIRECTORY=str(state / "files"), MIYU_MULTIPART_DIRECTORY=str(root / "parts"),
                   MIYU_HTTPS_DIRECTORY=str(certs), MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE=str(root / "unused"),
                   MIYU_HUTB_CORPUS_ROOT=str(root / "empty"), MIYU_HUTB_FACULTY_INDEX=str(root / "unused.tsv"))
        # 普通回归走模型缺席的降级路径。显式验收时仅复制已训练的合成分类器，
        # 不加载任何日常数据库、业务原件、校园语料和外部模型凭据。
        if with_model:
            dst = stage_classifier(root)
            env["MIYU_ISOLATED_MODEL_DIRECTORY"] = str(dst.parent)
            summary["modelVersion"] = dst.name
            summary["classifierSha256"] = hashlib.sha256((dst / "miyu-classifier").read_bytes()).hexdigest()
        load_selected(env, state / "mysql.env", {"MIYU_DB_MIGRATION_PASSWORD", "MIYU_DB_APP_PASSWORD"})
        summary["regression"] = verify(build, env)
        env.pop("MIYU_ISOLATED_MODEL_DIRECTORY", None)
        run([BACKEND / "local/https/prepare.sh"], root, env)
        load_selected(env, certs / "runtime.env", {"MIYU_SESSION_SIGNING_KEY", "MIYU_FILE_STORAGE_KEY"})
        load_selected(env, certs / "demo.env", {"MIYU_DEMO_" + role for role in
                                                ("OWNER", "APPLICANT", "ADMIN", "AUDITOR", "SUPERADMIN")})
        env["MIYU_ISOLATED_HTTPS"] = "true"
        env["MIYU_HTTPS_EVENTS"] = str(root / "api-events")
        summary["https"] = verify(build, env, transport=True)
        # 保留原始请求记录只会让这次合成测试的关联编号进入交付物。仅汇总五列格式与结果分布。
        events = {}
        request_ids = set()
        for archive in sorted((root / "api-events").glob("*.tsv")):
            for row in archive.read_text(encoding="ascii").splitlines():
                fields = row.split("\t")
                if len(fields) != 5 or fields[0][:10] != archive.stem or fields[2] not in {"AUTH", "FILE", "SHARE", "OTHER"}:
                    raise RuntimeError("请求事件字段或归档日期错误")
                try:
                    event_time = datetime.datetime.fromisoformat(fields[0])
                    trace = uuid.UUID(fields[1])
                except ValueError:
                    raise RuntimeError("请求事件缺少有效时间或请求编号") from None
                if (not fields[0].endswith("Z") or event_time.utcoffset() != datetime.timedelta(0)
                        or str(trace) != fields[1] or trace.version != 4 or trace in request_ids):
                    raise RuntimeError("请求事件时间、编号或唯一性异常")
                request_ids.add(trace)
                if fields[3] not in {"GET", "POST"} or fields[4] not in {"200", "400", "401", "403", "404"}:
                    raise RuntimeError("请求事件方法或状态不在本次测试范围内")
                events[fields[4]] = events.get(fields[4], 0) + 1
        # 对照发起 HTTP 请求的四个场景。账号摘要测试仅查数据库与服务，明文请求由容器终止。
        if events != {"200": 10, "400": 3, "401": 2, "403": 4}:
            raise RuntimeError("请求事件分布与预定 HTTPS 场景不符")
        summary["apiEventsByStatus"] = events
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--json", action="store_true", help="全部通过且环境回收后，向标准输出写入脱敏 JSON")
    parser.add_argument("--with-model", action="store_true", help="显式复验本机合成 TXT 模型，推理不可用时失败")
    args = parser.parse_args()
    os.umask(0o077)
    try:
        if sys.platform == "darwin":
            BASE["JAVA_HOME"] = run(["/usr/libexec/java_home", "-v", "21"], "/tmp", BASE).decode().strip()
        with tempfile.TemporaryDirectory(prefix="miyu-security-", dir="/tmp") as directory:
            evidence = check(Path(directory), args.with_model)
        evidence["completedAt"] = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")
        print("本机后端与传输验收通过，临时数据库、正文及证书已回收。", file=sys.stderr)
        if args.json:
            print(json.dumps(evidence, indent=2, sort_keys=True))
    except subprocess.CalledProcessError as error:
        sys.exit(f"准备环境失败，{Path(error.cmd[0]).name} 退出码 {error.returncode}。")
    except (OSError, RuntimeError, subprocess.TimeoutExpired, ET.ParseError) as error:
        sys.exit(f"验收中止，{error}")
