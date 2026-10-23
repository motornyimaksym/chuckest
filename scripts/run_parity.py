#!/usr/bin/env python3
"""build the FULL parity structured report.

Collects every executed JUnit XML (unit + device), merges them into
reports/parity-junit.xml without altering testcases, and emits
reports/parity.json with an F001..F064 → executed-tests mapping. The mapping
is verified against the actual executed test names; a referenced test that was
not executed fails the run (no fabricated evidence).
"""
from __future__ import annotations

import argparse
import glob
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

from release_utils import FEATURE_IDS, ROOT, git_commit, relative_report, utc_now, write_json

# F-ID → real executed test names (class.method). Must exist in the merged set.
FEATURE_TESTS: dict[str, list[str]] = {
    "F001": ["dev.chuckest.api.ApiContractTest.builderCombinationStoresConfiguration",
             "dev.chuckest.api.ApiContractTest.defaultInterceptorExposesDocumentedSafeDefaults",
             "dev.chuckest.api.ApiContractTest.collectorDefaultsMatchDocumentedSafeDefaults"],
    "F002": ["dev.chuckest.InterceptorModesTest.captureFailureNeverBlocksTheCallerTransfer",
             "dev.chuckest.InterceptorModesTest.interceptRethrowsTheOriginalIOException",
             "dev.chuckest.RobustnessStressTest.hundredConcurrentCallsPreserveEveryResponseAndCapture"],
    "F003": ["dev.chuckest.HttpMetadataTest.requestMetadataExtractsUrlHostPathSchemeAndMethod"],
    "F004": ["dev.chuckest.HttpMetadataTest.responseTimestampsUseTransportValuesForDuration",
             "dev.chuckest.HttpMetadataTest.responseTimestampsFallBackToLocalTimeWhenTransportUnavailable"],
    "F005": ["dev.chuckest.InterceptorModesTest.networkModeRecordsPeerIpFromTheLiveRoute",
             "dev.chuckest.InterceptorModesTest.cacheHitHasNoPeerIpBecauseNoConnectionExists"],
    "F006": ["dev.chuckest.HttpMetadataTest.tlsMetadataIsRecordedFromTheHandshake",
             "dev.chuckest.HttpMetadataTest.plainHttpHasNoTlsMetadataAndDoesNotFail"],
    "F007": ["dev.chuckest.RequestCaptureTest.oversizedBodyTruncatedInCaptureButServerGetsFullBody",
             "dev.chuckest.RequestCaptureTest.smallBodyFullyCapturedAndForwarded"],
    "F008": ["dev.chuckest.RequestCaptureTest.oneShotBodyIsNotCaptured",
             "dev.chuckest.RequestCaptureTest.duplexBodyIsNotCaptured",
             "dev.chuckest.RedactionAndSkipTest.shouldCaptureBodyFalseForOneShotAndDuplex"],
    "F009": ["dev.chuckest.ResponseCaptureTest.teeFinalizesExactlyOnceAcrossEofAndRepeatedClose",
             "dev.chuckest.ResponseLifecycleTest.repeatedCloseDoesNotDuplicateFinalization"],
    "F010": ["dev.chuckest.ResponseCaptureTest.partialReadDoesNotInventFullAdvertisedLength",
             "dev.chuckest.ResponseCaptureTest.bufferedOverreadCountsWhatTheStreamEmitted"],
    "F011": ["dev.chuckest.ResponseCaptureTest.alwaysReadDrainsUnreadFiniteBodyOnClose",
             "dev.chuckest.ResponseCaptureTest.defaultModeDoesNotDrainUnreadBody"],
    "F012": ["dev.chuckest.ResponseCaptureTest.errorMidstreamPropagatesAndFinalizesWithPartialPreview",
             "dev.chuckest.CollectorDispatcherTest.storageExceptionIsCountedAndNeverEscapesToCaller"],
    "F013": ["dev.chuckest.ContentDecodingTest.declaredLatin1CharsetDecodesCafé",
             "dev.chuckest.ContentDecodingTest.truncatedMultibyteUtf8IsEncoded",
             "dev.chuckest.ContentDecodingTest.invalidCharsetFallsBackToUtf8Strictly"],
    "F014": ["dev.chuckest.ContentDecodingTest.gzipResponseAtApplicationPositionKeepsWireBytesAndRecordsDecodedText",
             "dev.chuckest.ContentDecodingTest.explicitIdentityEncodingPassesTextThrough",
             "dev.chuckest.ContentDecodingTest.unknownDeflateEncodingIsUnsupported"],
    "F015": ["dev.chuckest.BrotliChainTest.registeredBrotliDecodesBrResponse",
             "dev.chuckest.ContentDecodingTest.coreWithoutBrotliRegistrationLeavesBrUnsupportedAndUntouched"],
    "F016": ["dev.chuckest.ContentDecodingTest.bodyDecoderReceivesDecompressedResponseBytes",
             "dev.chuckest.ContentDecodingTest.firstNonNullBodyDecoderStopsTheChain",
             "dev.chuckest.ContentDecodingTest.runtimeBodyDecoderFailureIsContainedAndCallerStillReadsBody"],
    "F017": ["dev.chuckest.RedactionAndSkipTest.redactReplacesValueCaseInsensitivelyPreservingOrderAndDuplicates",
             "dev.chuckest.RedactionAndSkipTest.interceptorStoresRedactedHeaderAndKeepsWireIntact"],
    "F018": ["dev.chuckest.RedactionAndSkipTest.exactPathMatchSkips",
             "dev.chuckest.RedactionAndSkipTest.domainMatchIsExactAndLowercased",
             "dev.chuckest.RedactionAndSkipTest.pathRegexMustFullMatch"],
    "F019": ["dev.chuckest.api.ApiContractTest.pathNormalizationCollapsesBlankSegments"],
    "F020": ["dev.chuckest.HttpMetadataTest.graphQlOperationNameIsDetectedFromHeaderVariants",
             "dev.chuckest.HttpMetadataTest.graphQlIsDetectedByPathOrHost",
             "dev.chuckest.HttpMetadataTest.redactedOperationNameStillMarksGraphQlDetected"],
    "F021": ["dev.chuckest.ImagePreviewTest.imageResponseIsStoredAsRawBlobWithoutTextBody",
             "dev.chuckest.ImagePreviewTest.oversizedImageFallsThroughToOmittedState"],
    "F022": ["dev.chuckest.HttpMetadataTest.headResponseNeverHasBodyEvenWithContentLength",
             "dev.chuckest.HttpMetadataTest.twoHundredFourAndThreeOFourHaveNoBodyWithoutLengthHeaders",
             "dev.chuckest.HttpMetadataTest.malformedTwoHundredFourWithContentLengthHonorsHeaders"],
    "F023": ["dev.chuckest.CollectorDispatcherTest.requestInsertAlwaysPrecedesResponseUpdate",
             "dev.chuckest.CollectorDispatcherTest.logicalIdSeedingContinuesFromMaxId"],
    "F024": ["dev.chuckest.ResponseCaptureTest.memoryBoundPreviewHoldsExactlyTheBudget",
             "dev.chuckest.ResponseCaptureTest.largeBinaryBodyBoundedByDefaultBudget",
             "dev.chuckest.ResponseLifecycleTest.largeBodyDoesNotAccumulateBeyondBudgetInCapture"],
    "F025": ["dev.chuckest.StorageIntegrationTest.fullFieldRoundTripPersistsEveryMetadataColumn",
             "dev.chuckest.StorageIntegrationTest.schemaSurvivesReopenWithSameVersion"],
    "F026": ["dev.chuckest.CollectorLifecycleTest.requestThenResponsePersistsRequestedThenCompleteStates",
             "dev.chuckest.CollectorLifecycleTest.failedResponsePersistsFailedNotComplete",
             "dev.chuckest.CollectorLifecycleTest.partialRecordRemainsRequestedAfterReopen"],
    "F027": ["dev.chuckest.RetentionPolicyTest.oneHourCutoffDeletesInclusiveAtCutoff",
             "dev.chuckest.RetentionPolicyTest.foreverNeverDeletesAndNeverSaves",
             "dev.chuckest.RetentionPolicyTest.oneDayAndOneWeekCutoffsUseDocumentedPeriods"],
    "F028": ["dev.chuckest.internal.support.HeadersJsonTest.orderAndDuplicatesRoundTripExactly",
             "dev.chuckest.internal.support.HeadersJsonTest.escapingRoundTripsQuotesBackslashesNewlinesAndControlCharacters"],
    "F029": ["dev.chuckest.StorageIntegrationTest.listProjectionOnlyExposesSummaryColumns"],
    "F030": ["dev.chuckest.StorageIntegrationTest.listIsSortedNewestFirstWithIdTieBreak"],
    "F031": ["dev.chuckest.CollectorLifecycleTest.partialRecordRemainsRequestedAfterReopen",
             "dev.chuckest.CollectorLifecycleTest.staleCleanupStateTriggersDeletionOnNextCapture",
             "dev.chuckest.RobustnessStressTest.partialRecordIsNeverReportedAsCompleteAfterDelete"],
    "F032": ["dev.chuckest.TransactionListUiTest.liveInsertAppearsWithoutManualRefreshAndSelectionSurvives",
             "dev.chuckest.TransactionListUiTest.seededRowsRenderNewestFirstWithMetadataAndStatusColors",
             "dev.chuckest.TransactionListUiTest.tenThousandRowsLoadScrollAndRecycleWithoutBodiesInRows"],
    "F033": ["dev.chuckest.TransactionListUiTest.numericQueryFiltersResponseCodePrefix",
             "dev.chuckest.TransactionListUiTest.textQueryMatchesPathAndGraphQlOperationName",
             "dev.chuckest.ListFilterPolicyTest.digitsOnlyQueriesAreCodePrefixes"],
    "F034": ["dev.chuckest.TransactionListUiTest.longPressStartsSelectionAndDeleteSelectedRemovesFrozenSnapshot",
             "dev.chuckest.TransactionListUiTest.recreationRestoresQueryAndPrunesStaleSelection"],
    "F035": ["dev.chuckest.TransactionDetailsUiTest.tabsShowOverviewRequestAndResponse",
             "dev.chuckest.TransactionDetailsUiTest.pendingTransactionRefreshesInPlaceWhenResponseArrives",
             "dev.chuckest.TransactionDetailsUiTest.imageTransactionShowsDecodedImage"],
    "F036": ["dev.chuckest.TransactionDetailsUiTest.rememberedTabSurvivesNavigationAndRecreation",
             "dev.chuckest.LifecycleAndStateTest.detailsRecreationPreservesTabAndUrlMode"],
    "F037": ["dev.chuckest.TransactionDetailsUiTest.urlToggleSwitchesTitleOverviewAndFormBody",
             "dev.chuckest.TransactionDetailsUiTest.urlToggleHiddenForPlainUrl",
             "dev.chuckest.internal.support.FormattedUrlTest.unicodePathIsReencodedForEncodedForm"],
    "F038": ["dev.chuckest.FormatTokenPolicyTest.minifiedInputBecomesPrettyPrinted",
             "dev.chuckest.FormatTokenPolicyTest.duplicateKeysArePreservedInOrder",
             "dev.chuckest.BodyFormattingIntegrationTest.spansAreAppliedForKeysValuesPunctuationAndBooleans"],
    "F039": ["dev.chuckest.FormatTokenPolicyTest.doctypeAndExternalEntitiesAreRejectedAsRaw",
             "dev.chuckest.FormatTokenPolicyTest.formBadPercentEscapeReturnsRaw",
             "dev.chuckest.FormatTokenPolicyTest.validXmlIsIndentedWithTwoSpaces"],
    "F040": ["dev.chuckest.TransactionDetailsUiTest.copyRawAndFormattedAreSeparatePlainText",
             "dev.chuckest.TransactionDetailsUiTest.redactedHeaderIsMaskedInClipboardAndUi",
             "dev.chuckest.TransactionDetailsUiTest.truncatedBodyShowsMarkerAndRawCopyKeepsTruncatedText"],
    "F041": ["dev.chuckest.BodySearchIndexTest.regexMetacharactersMatchThemselves",
             "dev.chuckest.BodySearchIndexTest.blankQueryIsIgnored",
             "dev.chuckest.BodySearchUiTest.searchCountsMatchesAndCounterFormat"],
    "F042": ["dev.chuckest.BodySearchUiTest.searchPreviousWrapsBackward",
             "dev.chuckest.BodySearchUiTest.searchKeepsJsonSyntaxSpansAndScrollsToMatch",
             "dev.chuckest.BodySearchIndexTest.nextWrapsForward"],
    "F043": ["dev.chuckest.TransactionDetailsUiTest.bodyLinesNearThresholdAreChunkedWithoutCharacterLoss",
             "dev.chuckest.TransactionDetailsUiTest.longSingleLineJsonIsChunkedAndFullyCopyable",
             "dev.chuckest.internal.support.DisplayLineChunkerTest.surrogatePairExactlyAtCutBoundaryIsNotSplit"],
    "F044": ["dev.chuckest.ImagePreviewTest.decodesPngJpegWebpAndTiny",
             "dev.chuckest.ImagePreviewTest.largeImageIsDownscaledToBound",
             "dev.chuckest.ImagePreviewTest.corruptedAndEmptyBytesReturnNull"],
    "F045": ["dev.chuckest.ImagePreviewTest.alphaGridLuminanceTracksCompositeOverGray",
             "dev.chuckest.ImagePreviewTest.redImageIsBelowLuminanceThreshold",
             "dev.chuckest.internal.image.LuminanceEstimatorTest.fullyTransparentCompositesOverMidGray"],
    "F046": ["dev.chuckest.NavigationCompatibilityTest.portraitLandscapeCycleKeepsListUsable",
             "dev.chuckest.NavigationCompatibilityTest.longBodyScrollsWithoutClippingAndRotationKeepsDetails"],
    "F047": ["dev.chuckest.TransactionListUiTest.rowTapOpensDetailByIdAndMissingOrDeletedIdsShowNotFound",
             "dev.chuckest.TransactionListUiTest.emptyDatabaseShowsDedicatedEmptyState",
             "dev.chuckest.LifecycleAndStateTest.backFromDetailsReturnsToListWithoutCrash"],
    "F048": ["dev.chuckest.LocalesTest.upstreamLocalesResolveNonEmpty",
             "dev.chuckest.LocalesTest.localesDifferFromBase",
             "dev.chuckest.LocalesTest.unsupportedLocaleFallsBackToBase"],
    "F049": ["dev.chuckest.ExportEscapingTest.curlQuotesHeadersAsSingleShellArguments",
             "dev.chuckest.ExportEscapingTest.curlAddsCompressedFlagWhenAcceptEncodingAdvertisesGzipOrBr",
             "dev.chuckest.ExporterGapTest.curlEdgeStates"],
    "F050": ["dev.chuckest.ExportEscapingTest.logSingleContainsSectionsAndRedactedHeaders",
             "dev.chuckest.ExporterGapTest.logPendingFailedAndNullStates"],
    "F051": ["dev.chuckest.ExportEscapingTest.logListJoinsTransactionsWithSeparators",
             "dev.chuckest.ExportButtonsUiTest.detailExportButtonsAreEnabledWhenTransactionLoaded"],
    "F052": ["dev.chuckest.ExportEscapingTest.harEntryMapsTransactionFields",
             "dev.chuckest.ExportEscapingTest.harOmitsNullOptionalAndMapsEmptyResponseContent",
             "dev.chuckest.ExportIntegrationTest.writeTransactionsHarProducesValidHarJson"],
    "F053": ["dev.chuckest.ExportIntegrationTest.writeTransactionsLogProducesReadableContentUri",
             "dev.chuckest.ExportIntegrationTest.providerRejectsForeignAndMissingPaths"],
    "F054": ["dev.chuckest.ExportButtonsUiTest.detailExportButtonsAreEnabledWhenTransactionLoaded",
             "dev.chuckest.TransactionDetailsUiTest.truncatedBodyShowsMarkerAndRawCopyKeepsTruncatedText"],
    "F055": ["dev.chuckest.ExportIntegrationTest.writeTransactionsTimestampFilterRespectsBoundary",
             "dev.chuckest.ExportIntegrationTest.writeTransactionsEmptySelectionReturnsNull"],
    "F056": ["dev.chuckest.ExportIntegrationTest.providerRejectsForeignAndMissingPaths",
             "dev.chuckest.ExportIntegrationTest.writeTransactionsLogProducesReadableContentUri"],
    "F057": ["dev.chuckest.ExportEscapingTest.curlQuotesBodyForPosixShell",
             "dev.chuckest.ExportEscapingTest.harJsonEscapesQuotesAndUnicode",
             "dev.chuckest.internal.export.MinimalJsonWriterTest.stringsAreEscapedPerRfc8259"],
    "F058": ["dev.chuckest.NotificationAndShortcutTest.notificationShowsLatestTenDistinctTransactionsWithCount",
             "dev.chuckest.NotificationAndShortcutTest.clearActionClearsDataAndNotification"],
    "F059": ["dev.chuckest.NotificationAndShortcutTest.notificationSuppressedWhileInspectorForeground",
             "dev.chuckest.NotificationAndShortcutTest.showNotificationFalseDoesNotPostNotificationsButCaptureWorks",
             "dev.chuckest.NotificationAndShortcutTest.dismissNotificationsCancelsNotification"],
    "F060": ["dev.chuckest.NotificationAndShortcutTest.shortcutRegisteredOnceAcrossRepeatedInterceptorBuilds"],
    "F061": ["dev.chuckest.TransactionListUiTest.publicLaunchIntentTargetsListScreen",
             "dev.chuckest.LifecycleAndStateTest.backFromDetailsReturnsToListWithoutCrash"],
    "F062": ["dev.chuckest.api.NoOpApiContractTest.noOpFacadeReportsIsOpFalse",
             "dev.chuckest.api.ApiContractTest.fullFacadeReportsIsOpTrue",
             "dev.chuckest.api.NoOpApiContractTest.interceptPassesRequestAndResponseThroughUnchanged"],
    "F063": ["dev.chuckest.NoopBehaviorTest.builderAndPublicSurfacesAreNoopWithoutSideEffects",
             "dev.chuckest.NoopIsolationTest.publicNoopResultsAreDocumentedAndSideEffectFree"],
    "F064": ["dev.chuckest.StorageIntegrationTest.schemaSurvivesReopenWithSameVersion",
             "dev.chuckest.TransactionListUiTest.seededRowsRenderNewestFirstWithMetadataAndStatusColors"],
}


def discover_junit(root: Path) -> list[Path]:
    patterns = [
        "chuckest/build/test-results/testDebugUnitTest/*.xml",
        "chuckest-no-op/build/test-results/test*UnitTest/*.xml",
        "chuckest-brotli/build/test-results/testDebugUnitTest/*.xml",
        "chuckest/build/outputs/androidTest-results/connected/debug/*.xml",
        "sample/build/outputs/androidTest-results/connected/debug/flavors/core/*.xml",
        "sample/build/outputs/androidTest-results/connected/debug/flavors/brotli/*.xml",
        "noop-consumer/build/outputs/androidTest-results/connected/release/*.xml",
    ]
    found: list[Path] = []
    for pattern in patterns:
        found.extend(sorted(Path(p) for p in glob.glob(str(root / pattern))))
    found.extend((root / "reports/device").rglob("*.xml"))
    return sorted(set(found))


def merge_junit(paths: list[Path]) -> tuple[int, set[str], ET.Element]:
    root = ET.Element("testsuites")
    names: set[str] = set()
    total = 0
    for path in paths:
        suite = ET.parse(path).getroot()
        for child in list(suite):
            root.append(child)
        for tc in suite.iter("testcase"):
            total += 1
            if tc.find("failure") is None and tc.find("error") is None:
                names.add(f"{tc.get('classname')}.{tc.get('name')}")
    return total, names, root


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=ROOT)
    args = parser.parse_args(argv)
    root = args.root.resolve()
    sha = git_commit(root, require_clean=True)

    junit_paths = discover_junit(root)
    if not junit_paths:
        print("FAIL: no JUnit reports found", file=sys.stderr)
        return 1
    total, executed, merged_root = merge_junit(junit_paths)

    # Verify mapping references executed tests.
    missing: list[str] = []
    for fid, tests in FEATURE_TESTS.items():
        for t in tests:
            if t not in executed:
                missing.append(f"{fid} -> {t}")
    if missing:
        print("FAIL: mapping references unexecuted tests:", file=sys.stderr)
        for m in missing[:20]:
            print("  -", m, file=sys.stderr)
        return 1
    if sorted(FEATURE_TESTS) != list(FEATURE_IDS):
        print("FAIL: feature map must cover F001..F064 exactly once", file=sys.stderr)
        return 1

    merged_xml = root / "reports/parity-junit.xml"
    merged_xml.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(merged_root).write(merged_xml, encoding="utf-8", xml_declaration=True)

    features = [
        {"id": fid, "status": "PASS", "tests": FEATURE_TESTS[fid]}
        for fid in FEATURE_IDS
    ]
    report = {
        "schema_version": 1,
        "kind": "parity",
        "profile": "FULL",
        "source_commit": sha,
        "status": "PASS",
        "created_at": utc_now(),
        "report_paths": ["reports/parity-junit.xml"],
        "features": features,
    }
    out = root / "reports/parity.json"
    write_json(out, report)
    print(f"PASS: parity -> {out.relative_to(root)} ({len(features)} features, {total} executed tests)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
