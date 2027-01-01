import unittest
from pathlib import Path


def method_body(source: str, signature: str) -> str:
    start = source.find(signature)
    if start < 0:
        raise AssertionError(f"Method not found: {signature}")
    opening = source.find("{", start)
    if opening < 0:
        raise AssertionError(f"Method body not found: {signature}")
    depth = 0
    for index in range(opening, len(source)):
        if source[index] == "{":
            depth += 1
        elif source[index] == "}":
            depth -= 1
            if depth == 0:
                return source[start:index + 1]
    raise AssertionError(f"Unclosed method: {signature}")


class PlaybackExportArchitectureContractTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        root = Path(__file__).resolve().parents[1]
        extension = root / "extensions/extension/src/main/java/app/elevenreader/extension"
        cls.bridge = (extension / "OfflineAudioExportBridge.java").read_text(encoding="utf-8")
        cls.crash = (extension / "CrashLogProvider.java").read_text(encoding="utf-8")
        cls.export_log = (extension / "ExportLogStore.java").read_text(encoding="utf-8")
        cls.patch = (root / "patches/src/main/kotlin/app/elevenreader/patches/OfflineAudioExportPatch.kt").read_text(encoding="utf-8")
        cls.assembler = (extension / "M4bAssembler.java").read_text(encoding="utf-8")

    def test_export_scheduler_uses_uidt_without_workmanager_fallback(self):
        enqueue = method_body(self.bridge, "private static void enqueueExportWork(")
        self.assertIn("scheduleUserInitiatedExport", enqueue)
        self.assertIn("Build.VERSION.SDK_INT < 34", enqueue)
        self.assertNotIn("getWorkManager", enqueue)
        self.assertNotIn("WorkManagerResourceContext", self.bridge)
        self.assertNotIn("WorkManager.initialize", self.bridge)
        self.assertNotIn("Utils->setContext", self.patch)
        self.assertIn("cancelLegacyWorkManagerJobs", self.patch)
        self.assertIn("android.permission.RUN_USER_INITIATED_JOBS", self.patch)
        self.assertIn("app.elevenreader.extension.PlaybackExportJobService", self.patch)
        self.assertIn("android.permission.BIND_JOB_SERVICE", self.patch)
        self.assertNotIn('ensureService("androidx.work.impl.background.systemjob.SystemJobService")', self.patch)
        self.assertNotIn('ensureService("androidx.work.impl.foreground.SystemForegroundService")', self.patch)
        self.assertNotIn('ensureReceiver("androidx.work.impl.utils.ForceStopRunnable', self.patch)
        cancel = method_body(self.bridge, "private static void cancelLegacyWorkManagerExports(")
        self.assertIn('worker_class_name = ?', cancel)
        self.assertIn("PlaybackExportWorker", cancel)
        self.assertIn('getString("EXTRA_WORK_SPEC_ID")', cancel)

    def test_only_one_export_pipeline_can_mutate_shared_checkpoints_at_a_time(self):
        wrapper = method_body(self.bridge, "public static Uri runExportRequest(")
        self.assertIn("EXPORT_EXECUTION_LOCK.tryLock", wrapper)
        self.assertIn("runExportRequestInternal(", wrapper)
        self.assertIn("EXPORT_EXECUTION_LOCK.unlock()", wrapper)
        self.assertIn("retrying from verified checkpoints", wrapper)

    def test_manual_uidt_resume_uses_a_fresh_job_identity(self):
        self.assertIn("PREF_UIDT_GENERATION", self.bridge)
        self.assertIn("generation * 0x9e3779b9", self.bridge)
        resume = method_body(self.bridge, "private static void resumePendingExport(")
        self.assertIn("PREF_UIDT_GENERATION", resume)
        self.assertIn("PREF_UIDT_CANCEL_REQUESTED, false", resume)

    def test_explicit_cancel_is_atomic_and_blocks_automatic_requeue(self):
        auto_resume = method_body(self.bridge, "private static void tryAutoExport(Activity activity, boolean replaceExisting)")
        self.assertIn("PREF_PAUSED", auto_resume)
        self.assertIn("PREF_UIDT_CANCEL_REQUESTED", auto_resume)
        self.assertIn('"PAUSED".equals(preferences.getString(PREF_UIDT_STATE', auto_resume)
        self.assertIn('"FAILED".equals(preferences.getString(PREF_UIDT_STATE', auto_resume)
        cancel = method_body(self.bridge, "private static synchronized void cancelUserInitiatedExport(")
        self.assertIn(".putBoolean(PREF_UIDT_CANCEL_REQUESTED, true)", cancel)
        self.assertIn(".putBoolean(PREF_PAUSED, true)", cancel)
        self.assertIn(".putString(PREF_UIDT_STATE, \"PAUSED\")", cancel)
        self.assertIn(".commit()", cancel)
        self.assertLess(cancel.index(".putBoolean(PREF_UIDT_CANCEL_REQUESTED, true)"),
                        cancel.index("scheduler.cancel(jobId)"))
        manual_resume = method_body(self.bridge, "private static void resumePendingExport(")
        self.assertIn("PREF_UIDT_CANCEL_REQUESTED, false", manual_resume)

    def test_uidt_task_manager_stop_is_detected_and_notification_has_cancel_action(self):
        bridge_active = method_body(self.bridge, "private static boolean isUserInitiatedExportActive(")
        self.assertIn("PREF_UIDT_PROCESS_ID", bridge_active)
        reconcile = method_body(self.bridge, "private static void reconcileInterruptedUserInitiatedExport(")
        self.assertIn("Android stopped the export. Resume manually", reconcile)
        self.assertIn("reconcileInterruptedUserInitiatedExport(activity.getApplicationContext(), preferences)", self.bridge)
        job_path = Path(__file__).resolve().parents[1] / "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackExportJobService.java"
        job = job_path.read_text(encoding="utf-8")
        self.assertIn("PlaybackExportCancelReceiver.ACTION_CANCEL", job)
        self.assertIn("Cancel export", job)
        receiver_path = Path(__file__).resolve().parents[1] / "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackExportCancelReceiver.java"
        receiver = receiver_path.read_text(encoding="utf-8")
        self.assertIn("cancelExportFromNotification(context)", receiver)
        self.assertIn("PlaybackExportCancelReceiver", self.patch)
        self.assertIn("PREF_UIDT_PROCESS_ID", self.bridge)
        self.assertIn("PREF_PROCESS_ID, android.os.Process.myPid()", job)
        self.assertIn("PREF_PROCESS_ID, -1", job)

    def test_schedule_and_cancel_are_serialized_and_auto_schedule_obeys_cancel(self):
        schedule = method_body(self.bridge, "private static synchronized void scheduleUserInitiatedExport(")
        cancel = method_body(self.bridge, "private static synchronized void cancelUserInitiatedExport(")
        self.assertIn("uidt_export_auto_schedule_blocked_user_cancel", schedule)
        self.assertIn("if (!replace && preferences.getBoolean(PREF_UIDT_CANCEL_REQUESTED, false))", schedule)
        self.assertIn("scheduler.cancel(jobId)", cancel)
    def test_automatic_schedule_never_clears_a_concurrent_cancel_latch(self):
        schedule = method_body(self.bridge, "private static synchronized void scheduleUserInitiatedExport(")
        self.assertIn("if (replace) scheduleEditor.putBoolean(PREF_UIDT_CANCEL_REQUESTED, false)", schedule)
        self.assertIn("boolean saved = scheduleEditor.commit()", schedule)
        auto_resume = method_body(self.bridge, "private static void tryAutoExport(Activity activity, boolean replaceExisting)")
        self.assertIn("PREF_UIDT_CANCEL_REQUESTED", auto_resume)
        self.assertIn("enqueueExportWork(activity.getApplicationContext(), new File(requestPath), workName, replaceExisting)", auto_resume)

    def test_saved_audio_can_be_assembled_without_a_live_stream(self):
        run = method_body(self.bridge, "private static Uri runExportRequestInternal(")
        self.assertIn('request.optBoolean("assembleOnly", false)', run)
        self.assertIn("selection, assembleOnly,", run)
        self.assertIn('request.optString("checkpointSelectionKey", request.optString("selectionKey", "all"))', run)
        export = method_body(self.bridge, "private static File exportPlaybackBook(")
        self.assertIn("if (assembleOnly && !missing.isEmpty())", export)
        self.assertIn("Object isolatedService = missing.isEmpty() ? null", export)

    def test_discarded_selection_remains_available_for_assembly_and_management(self):
        discard = method_body(self.bridge, "private static void discardPendingRequest(")
        self.assertIn("PREF_LAST_CHECKPOINT_REQUEST", discard)
        self.assertIn("PREF_LAST_CHECKPOINT_WORK_NAME", discard)
        self.assertNotIn("request.delete()", discard)
        assemble = method_body(self.bridge, "private static void assembleSavedAudio(")
        self.assertIn("showSavedChapterManager(activity)", assemble)
        manager = method_body(self.bridge, "private static void showSavedChapterManager(")
        self.assertIn("PREF_LAST_CHECKPOINT_REQUEST", manager)
    def test_saved_selection_resume_assembly_and_deletion_are_serialized(self):
        assemble = method_body(self.bridge, "private static void startSavedAudioAssembly(")
        self.assertIn("checkpointSelectionKey", assemble)
        self.assertIn("selectedChapterIndices", assemble)
        self.assertIn("putBoolean(PREF_PENDING, true)", assemble)
        resume = method_body(self.bridge, "private static void resumePendingExport(")
        self.assertIn("PREF_LAST_CHECKPOINT_REQUEST", resume)
        self.assertIn("putBoolean(PREF_PENDING, true)", resume)
        self.assertIn("putString(PREF_REQUEST_PATH, requestPath)", resume)
        delete_all = method_body(self.bridge, "private static void deleteSavedCheckpoints(")
        self.assertIn("EXPORT_EXECUTION_LOCK.tryLock", delete_all)
        delete_one = method_body(self.bridge, "private static void showSavedChapterManager(")
        self.assertIn("EXPORT_EXECUTION_LOCK.tryLock", delete_one)
    def test_saved_selection_controls_remain_visible_after_discard(self):
        dashboard = method_body(self.bridge, "private static void showExportChoices(")
        self.assertIn("PREF_LAST_CHECKPOINT_REQUEST", dashboard)
        self.assertIn("hasSavedSelection", dashboard)
        self.assertIn("if (hasSavedSelection)", dashboard)
        self.assertIn("Assemble saved chapters", dashboard)
        self.assertIn("Manage saved chapters", dashboard)
    def test_dashboard_exposes_cancel_assemble_change_selection_and_delete(self):
        dashboard = method_body(self.bridge, "private static void showExportChoices(")
        for label in ("Cancel generation", "Assemble saved chapters", "Change selection",
                      "Delete saved chapter audio"):
            self.assertIn(label, dashboard)
        self.assertIn("assembleSavedAudio(activity)", self.bridge)
        self.assertIn("discardPendingRequest(activity)", self.bridge)
        self.assertIn("deleteSavedCheckpoints(activity)", self.bridge)

    def test_saved_chapter_subset_assembly_reindexes_verified_checkpoints(self):
        manager = method_body(self.bridge, "private static void showSavedChapterManager(")
        self.assertIn("CHOICE_MODE_MULTIPLE", manager)
        self.assertIn("Assemble selected", manager)
        self.assertIn("selected.add(chapterIndices.get(i))", manager)
        start = method_body(self.bridge, "private static void startSavedAudioAssembly(")
        self.assertIn("checkpointSelectionKey", start)
        self.assertIn("selectedChapterIndices", start)
        export = method_body(self.bridge, "private static File exportPlaybackBook(")
        self.assertIn("row.sourceIndex", export)
        self.assertIn("sourceBookDirectory", export)
        self.assertIn("new ChapterResult(row.index, row.title, target", export)
        self.assertIn("if (!assembleOnly && streamingServiceRef == null)", export)

    def test_uidt_system_stop_does_not_become_user_cancel(self):
        service_path = Path(__file__).resolve().parents[1] / "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackExportJobService.java"
        service = service_path.read_text(encoding="utf-8")
        stopped = method_body(service, "public boolean onStopJob(")
        self.assertIn("if (replacedByNewRequest)", stopped)
        self.assertIn("boolean reschedule = !appCancelled && !userStopped", stopped)
        execute = method_body(service, "private void execute(")
        self.assertLess(execute.index("if (active.stopped.get())"),
                        execute.index("else if (active.cancelled.get()"))
        self.assertIn("Do not overwrite a system-retry state with a user-cancel state", execute)

    def test_android_14_plus_uses_user_initiated_transfer_jobs(self):
        self.assertIn("setUserInitiated(true)", self.bridge)
        self.assertIn("setPersisted(true)", self.bridge)
        self.assertIn("JobInfo.NETWORK_TYPE_ANY", self.bridge)
        self.assertIn("PlaybackExportJobService.class", self.bridge)
        self.assertIn("android.permission.RUN_USER_INITIATED_JOBS", self.patch)
        self.assertIn("app.elevenreader.extension.PlaybackExportJobService", self.patch)
        service_path = Path(__file__).resolve().parents[1] / "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackExportJobService.java"
        service = service_path.read_text(encoding="utf-8")
        self.assertIn("extends JobService", service)
        self.assertIn("setNotification", service)
        self.assertIn("jobFinished(parameters, retryScheduled)", service)
        self.assertIn("return reschedule;", service)
        self.assertIn("runExportRequest(", service)
        self.assertIn("PREF_HEARTBEAT", service)
        self.assertIn("scheduleAtFixedRate", service)
        self.assertIn("mainHandler.post", service)
        self.assertIn("stopHeartbeat(active)", service)
        self.assertIn("PREF_HEARTBEAT, 0L", service)
        self.assertIn("isUserInitiatedExportActive", self.bridge)
        self.assertIn("getPendingJob(jobId)", self.bridge)
        active = method_body(self.bridge, "private static boolean isUserInitiatedExportActive(")
        self.assertIn("PREF_UIDT_CANCEL_REQUESTED", active)

    def test_active_export_never_uses_native_offline_pipeline(self):
        for signature in (
            "public static Object dispatchDownloadAction(",
            "private static void beginExport(Activity activity, ExportSelection selection, boolean previewBeforeAssembly)",
            "public static Uri runExportRequest(",
            "private static File exportPlaybackBook(",
            "private static void captureAndExportRange(",
        ):
            body = method_body(self.bridge, signature)
            for forbidden in ("OfflineReadsService", "downloadAllChapters", "OfflineChapterAudioCollector",
                              "offlineConversion", "offline_conversion"):
                self.assertNotIn(forbidden, body, f"{signature} must stay on normal playback")

    def test_legacy_offline_export_components_are_absent(self):
        root = Path(__file__).resolve().parents[1]
        removed = (
            "patches/src/main/kotlin/app/elevenreader/export/BookExportCoordinator.kt",
            "patches/src/main/kotlin/app/elevenreader/export/OfflineChapterAudioCollector.kt",
            "patches/src/main/kotlin/app/elevenreader/export/OfflineExportArchiveWriter.kt",
            "worker/assemble_offline_export.py",
            "worker/test_offline_export.py",
            "worker/termux-assemble.sh",
            "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackAudioChunkCache.java",
            "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackCacheArchiveExporter.java",
            "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackStreamCaptureBridge.java",
            "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackChunkSequence.java",
            "worker/java/app/elevenreader/extension/PlaybackChunkSequenceSmokeTest.java",
        )
        for relative in removed:
            self.assertFalse((root / relative).exists(), f"Legacy offline component remains: {relative}")
        self.assertNotIn("getOfflineReadData", self.bridge)
        self.assertNotIn("isOfflineReady", self.bridge)

    def test_player_download_actions_route_to_exporter(self):
        body = method_body(self.bridge, "public static Object dispatchDownloadAction(")
        self.assertIn("showExportStartOptions", body)
        self.assertIn("cancelExport", body)
        self.assertIn("invokeOriginalCallback", body)
        self.assertIn("RETRY_DOWNLOAD", body)
        self.assertIn("CANCEL_DOWNLOAD", body)

    def test_export_settings_require_explicit_scope_and_preserve_active_request(self):
        begin = method_body(self.bridge, "private static void beginExport(Activity activity, ExportSelection selection, boolean previewBeforeAssembly)")
        self.assertIn("PREF_PENDING", begin)
        self.assertIn("An export is already pending", begin)
        self.assertLess(begin.index("existing.getBoolean(PREF_PENDING, false)"),
                        begin.index("persistPendingExport(activity, readId, voiceId)"))
        options = method_body(self.bridge, "private static void showExportStartOptions(")
        self.assertIn("Full audiobook", options)
        self.assertIn("Choose chapters", options)
        dashboard = method_body(self.bridge, "private static void showExportChoices(")
        for action in ("Create audiobook", "Choose chapters", "Export progress", "Audiobook export log"):
            self.assertIn(action, dashboard)
        self.assertIn("No active export", dashboard)


    def test_normal_playback_stream_is_the_audio_source(self):
        self.assertIn("WssStreamingSessionChunkEmitFingerprint", self.patch)
        self.assertIn("captureEnrichedAudioChunk", self.patch)
        self.assertIn("ReadsStreamingService", self.bridge)
        self.assertIn("streamingServiceRef", self.bridge)
        capture = method_body(self.bridge, "private static void captureAndExportRange(")
        self.assertIn('open.invoke(service, streamUrl, sessionStart, readId)', capture)
        self.assertIn('.appendPath("v1").appendPath("reader").appendPath("reads")', capture)
        self.assertIn('.appendPath("stream").appendPath("v2").appendPath(readId)', capture)
        self.assertIn('.appendQueryParameter("voice_id", voiceId)', capture)
        self.assertIn('.appendQueryParameter("offset", Long.toString(sessionStart))', capture)
        self.assertIn('streamUri.appendQueryParameter("expressiveness", expressiveness)', capture)
        self.assertLess(capture.index('open.invoke(service, streamUrl, sessionStart, readId)'),
                        capture.index('setFieldValue(session, "tag", tag)'))
        self.assertLess(capture.index('setFieldValue(session, "tag", tag)'),
                        capture.index("getNextChunk.invoke(session)"))
        self.assertIn("playback_capture_identity_bound", capture)
        self.assertNotIn("safeGetQueryParameter", self.bridge)
        self.assertNotIn("normalizeStreamingUriArgument", self.bridge)
        hook = method_body(self.bridge, "public static void captureEnrichedAudioChunk(")
        self.assertLess(hook.index("captureNormalPlaybackStreamConfiguration(session)"),
                        hook.index('findField(session.getClass(), "tag")'))
        config = method_body(self.bridge, "private static void captureNormalPlaybackStreamConfiguration(")
        self.assertIn('fieldValue(session, "uri")', config)
        self.assertIn('putString(PREF_STREAM_WS_BASE, wsBase)', config)
        self.assertIn('putString(PREF_STREAM_READ_ID, readId)', config)
        begin = method_body(self.bridge, "private static void beginExport(Activity activity, ExportSelection selection, boolean previewBeforeAssembly)")
        self.assertIn('request.put("wsBase", wsBase)', begin)
        self.assertIn("Please play the book once first", begin)

    def test_obsolete_opaque_uri_workaround_is_removed(self):
        self.assertNotIn("StreamingApiVoiceIdUriFingerprint", self.patch)
        self.assertNotIn("safeGetQueryParameter", self.patch)
        self.assertNotIn("safeGetQueryParameter", self.bridge)
        self.assertNotIn("normalizeStreamingUriArgument", self.bridge)
        self.assertNotIn("opaque_uri_recovery", self.bridge)

    def test_capture_hook_walks_nested_synthetic_owners_to_the_real_wss_session(self):
        self.assertIn("findOwningStreamingSession(collector)", self.bridge)
        resolver = method_body(self.bridge, "private static Object findOwningStreamingSession(")
        self.assertIn('"io.elevenlabs.data.services.WssStreamingSession"', resolver)
        self.assertIn('findField(current.getClass(), "this$0")', resolver)
        self.assertIn("depth < 6", resolver)
        self.assertNotIn('findField(collector.getClass(), "this$0")', method_body(
            self.bridge, "public static void captureEnrichedAudioChunk("))

    def test_capture_hook_exposes_session_binding_and_payload_type_failures(self):
        capture = method_body(self.bridge, "public static void captureEnrichedAudioChunk(")
        for event in ("normal_playback_chunk_hook_seen", "normal_playback_chunk_session_tag_missing",
                      "normal_playback_chunk_session_tag_unregistered",
                      "normal_playback_chunk_capture_session_matched",
                      "normal_playback_chunk_payload_types"):
            self.assertIn(event, capture)
        self.assertIn("CAPTURE_HOOK_DIAGNOSTICS.add(key)", self.bridge)
        self.assertIn("Deduplicate by event kind", self.bridge)
        self.assertIn("unsupported audio or alignment value types", capture)

    def test_failed_worker_retains_the_step_that_failed(self):
        service_path = Path(__file__).resolve().parents[1] / "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackExportJobService.java"
        service = service_path.read_text(encoding="utf-8")
        execute = method_body(service, "private void execute(")
        self.assertIn('preferences.getString(PREF_STAGE, "Unknown export step")', execute)
        self.assertIn('"Failed during " + failedAtStage', execute)
        self.assertIn('"export_failed_at_stage " + failedAtStage', execute)

    def test_capture_failure_reports_chunk_shape_without_accepting_unaligned_audio(self):
        capture = method_body(self.bridge, "public static void captureEnrichedAudioChunk(")
        self.assertIn("normal_playback_chunk_alignment_missing chunkClass=", capture)
        self.assertIn("describeChunkShape(enrichedChunk)", capture)
        self.assertIn("refusing to save unaligned audio", capture)
        self.assertIn("normal_playback_empty_control_chunk_ignored", capture)
        self.assertIn("audio_chunk_checkpoint_saved", capture)
        self.assertIn("private static String describeChunkShape(", self.bridge)

    def test_alignmentless_audio_diagnostics_are_content_safe_and_actionable(self):
        capture = method_body(self.bridge, "public static void captureEnrichedAudioChunk(")
        self.assertIn("describeAlignmentlessPayload(enrichedChunk, audioValue)", capture)
        helper = method_body(self.bridge, "private static String describeAlignmentlessPayload(")
        for field in ("isModeratedText", "getSpeakers", "decodedBytes", "audioSignature"):
            self.assertIn(field, helper)
        self.assertIn("Base64.decode(encoded, Base64.DEFAULT)", helper)
        self.assertIn("encoded.length() > 64 * 1024", helper)
        self.assertIn("decodeSkipped=diagnostic-size-limit", helper)
        self.assertNotIn("append(encoded)", helper)
        self.assertIn("private static String describeAudioSignature(", self.bridge)

    def test_terminal_worker_state_cannot_be_overridden_by_stale_heartbeat(self):
        status = method_body(self.bridge, "private static void showExportStatus(")
        self.assertIn('boolean terminalState = "FAILED".equals(workerState)', status)
        self.assertIn('|| "PAUSED".equals(workerState) || "COMPLETED".equals(workerState)', status)
        self.assertIn('if (!terminalState && freshHeartbeat)', status)
        self.assertIn('else if (!terminalState && active)', status)

    def test_nonempty_unaligned_audio_is_preserved_and_retried_at_exact_offset(self):
        capture = method_body(self.bridge, "public static void captureEnrichedAudioChunk(")
        self.assertIn("persistPendingUnalignedChunk(", capture)
        self.assertIn("new UnalignedAudioChunkException(offset, audioHash, audioLength)", capture)
        persist = method_body(self.bridge, "private static String persistPendingUnalignedChunk(")
        for token in ("pending-unaligned", "audioSha256", "MAX_PENDING_ALIGNMENT_BYTES",
                      "refusing to continue rather than dropping this payload", "output.getFD().sync()",
                      "if (temporary.exists()) temporary.delete()"):
            self.assertIn(token, persist + self.bridge)
        range_capture = method_body(self.bridge, "private static void captureAndExportRange(")
        self.assertIn("MAX_ALIGNMENT_RETRIES_PER_OFFSET", range_capture)
        self.assertIn("sessionStart = unaligned.offset", range_capture)
        self.assertIn("playback_alignment_retry", range_capture)
        self.assertIn("unaligned audio is preserved privately", range_capture)

    def test_pending_audio_is_resolved_only_by_matching_aligned_audio_or_verified_chapter(self):
        capture = method_body(self.bridge, "public static void captureEnrichedAudioChunk(")
        self.assertIn("resolvePendingUnalignedPayload(state.pendingDirectory, position, audio)", capture)
        resolver = method_body(self.bridge, "private static void resolvePendingUnalignedPayload(")
        self.assertIn('sha256(audio.getBytes(java.nio.charset.StandardCharsets.UTF_8))', resolver)
        self.assertIn('offset + "-" + hash.substring(0, 16) + ".json"', resolver)
        range_capture = method_body(self.bridge, "private static void captureAndExportRange(")
        self.assertLess(range_capture.index("writeChapterSidecar(bookDirectory, result)"),
                        range_capture.index("cleanupPendingAlignmentPayloads(bookDirectory"))
        self.assertIn("unaligned_audio_payloads_superseded_by_verified_chapter", self.bridge)

    def test_empty_unaligned_control_events_are_ignored_without_dropping_audio(self):
        capture = method_body(self.bridge, "public static void captureEnrichedAudioChunk(")
        self.assertIn("normal_playback_empty_control_chunk_ignored", capture)
        self.assertIn("if (audioValue == null || (audioValue instanceof String", capture)
        self.assertIn("if (audioValue instanceof String)", capture)

    def test_capture_failure_preserves_the_underlying_chunk_error(self):
        capture = method_body(self.bridge, "private static void captureAndExportRange(")
        self.assertIn('String detail = captureFailure.getMessage()', capture)
        self.assertIn('": " + detail', capture)

    def test_concurrent_main_pushes_calculate_distinct_release_versions(self):
        root = Path(__file__).resolve().parents[1]
        workflow = (root / ".github/workflows/build-latest.yml").read_text(encoding="utf-8")
        self.assertIn("git describe --tags --long --match 'v[0-9]*' HEAD", workflow)
        self.assertIn('version="${major}.${minor}.$((patch + distance))"', workflow)
        self.assertNotIn("git tag --list 'v[0-9]*' --sort=-v:refname", workflow)

    def test_release_metadata_commit_rebases_on_latest_main(self):
        root = Path(__file__).resolve().parents[1]
        workflow = (root / ".github/workflows/build-latest.yml").read_text(encoding="utf-8")
        self.assertIn("git clone --filter=blob:none --branch main", workflow)
        self.assertIn("git rebase origin/main", workflow)
        self.assertIn("for attempt in 1 2 3 4 5", workflow)
        self.assertIn("Could not push release metadata after five attempts.", workflow)

    def test_large_book_playback_progress_does_not_round_to_zero(self):
        root = Path(__file__).resolve().parents[1]
        service_path = root / "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackExportJobService.java"
        service = service_path.read_text(encoding="utf-8")
        execute = method_body(service, "private void execute(")
        self.assertIn("long tenthsPercent", execute)
        self.assertIn("captured * 1000L / total", execute)
        self.assertIn('+ "."', execute)
        self.assertIn('"Generating playback audio " + percentage', execute)
        self.assertIn("playback_capture_progress captured=", execute)
        self.assertIn("lastProgressTenths[0] != tenthsPercent", execute)

    def test_export_status_reports_preserved_unaligned_audio_payloads(self):
        status = method_body(self.bridge, "private static void showExportStatus(")
        self.assertIn('new File(bookDirectory, "pending-unaligned")', status)
        self.assertIn("pendingAlignmentPayloads++", status)
        self.assertIn("Pending unaligned audio preserved for retry:", status)
        self.assertIn("pendingPayloadBytes", status)

    def test_export_progress_emits_actionable_stages_and_chapter_checkpoints(self):
        capture = method_body(self.bridge, "private static void captureAndExportRange(")
        for event in ("Preparing chapters", "Connecting playback stream", "Playback stream connected",
                      "Saved audio chunk", "Building chapter", "Verifying chapter",
                      "chapter_checkpoint_verified", "All chapters in this range are verified"):
            self.assertIn(event, capture)
        self.assertIn("private static void reportExportStage(", self.bridge)
        self.assertIn('ExportLogStore.recordEvent("export_stage " + stage)', self.bridge)
        run = method_body(self.bridge, "private static Uri runExportRequestInternal(")
        self.assertIn("Reading export request and selected chapters", run)
        self.assertIn("Assembling chapter audio and writing M4B chapter navigation", run)
        self.assertIn("Saving completed M4B to Downloads/ElevenReader", run)

    def test_background_capture_is_silent_and_recoverable(self):
        clone = method_body(self.bridge, "private static Object cloneStreamingService(")
        resolver = method_body(self.bridge, "public static boolean ensurePlaybackServiceAvailable(")
        self.assertIn("createSilentSoundscapeIntentProvider", clone)
        self.assertIn("createNoOpDependencyProvider", clone)
        self.assertIn("generatedComponent", resolver)
        self.assertIn("readsStreamingServiceProvider", resolver)

    def test_download_publication_recovers_without_regenerating(self):
        run = method_body(self.bridge, "private static Uri runExportRequestInternal(")
        copy = method_body(self.bridge, "private static Uri copyToDownloads(")
        self.assertIn("requestIdentity", run)
        self.assertIn("recoverPublishedOutput", run)
        self.assertIn("PREF_LAST_COMPLETED_REQUEST_ID", run)
        self.assertIn("PREF_INFLIGHT_OUTPUT_URI", copy)
        self.assertIn("PREF_INFLIGHT_EXPECTED_BYTES", copy)
        recovery = method_body(self.bridge, "private static Uri recoverPublishedOutput(")
        self.assertIn("earlier request", recovery)
        self.assertIn("clearInflightPublication(context, inflightId)", recovery)
        self.assertIn("isMediaStorePublished(context, uri)", recovery)

    def test_m4b_and_export_logs_share_downloads_elevenreader_folder(self):
        copy = method_body(self.bridge, "private static Uri copyToDownloads(")
        self.assertIn('Environment.DIRECTORY_DOWNLOADS + "/ElevenReader"', copy)
        log_path = (Path(__file__).resolve().parents[1] /
                    "extensions/extension/src/main/java/app/elevenreader/extension/ExportLogStore.java")
        log_source = log_path.read_text(encoding="utf-8")
        save = method_body(log_source, "private static void saveFullLog(")
        self.assertIn('Environment.DIRECTORY_DOWNLOADS + "/ElevenReader"', save)
    def test_export_diagnostics_preserve_wrapped_capture_failure_causes(self):
        self.assertIn("Throwable cause = failure", self.export_log)
        self.assertIn("cause.getCause()", self.export_log)
        self.assertIn("causeDepth < 5", self.export_log)
        self.assertIn("Caused by:", self.export_log)

    def test_diagnostic_copy_and_clear_operate_on_complete_log_history(self):
        self.assertIn('setPositiveButton("Copy full .txt"', self.crash)
        self.assertIn("readCompleteLogHistory()", self.crash)
        self.assertIn("copyCompleteLogHistory(output)", self.crash)
        self.assertIn("private static boolean clearAllLogs()", self.crash)
        self.assertIn("process.destroy()", self.crash)
        self.assertIn("startLogcatCapture()", self.crash)
        self.assertIn("visible.setLength(0)", self.crash)

    def test_legacy_workmanager_worker_is_not_packaged_or_scheduled(self):
        root = Path(__file__).resolve().parents[1]
        worker = root / "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackExportWorker.java"
        self.assertFalse(worker.exists())
        self.assertIn("cancelLegacyWorkManagerExports", self.bridge)

    def test_background_job_extras_do_not_carry_book_metadata(self):
        schedule = method_body(self.bridge, "private static synchronized void scheduleUserInitiatedExport(")
        self.assertIn('extras.putString(UIDT_KEY_REQUEST_PATH, requestFile.getAbsolutePath())', schedule)
        self.assertIn('extras.putString(UIDT_KEY_WORK_NAME, workName)', schedule)
        self.assertNotIn('extras.putString("chapters"', schedule)
        self.assertIn('request.toString().getBytes("UTF-8")', self.bridge)

    def test_export_job_failures_retry_transient_errors_with_bounded_attempts(self):
        job = (Path(__file__).resolve().parents[1] /
            "extensions/extension/src/main/java/app/elevenreader/extension/PlaybackExportJobService.java").read_text(encoding="utf-8")
        execute = method_body(job, "private void execute(")
        self.assertIn("markExportFailed", execute)
        self.assertIn("jobFinished(parameters, retryScheduled)", execute)
        self.assertIn("isRetryableExportFailure(failure)", execute)
        self.assertIn('if (attempt > 3)', job)
        self.assertIn('attempt < 3', job)
        self.assertIn("export_auto_retry_scheduled", job)
        self.assertIn("SocketTimeoutException", job)
        self.assertIn("export cancelled", job)
        self.assertIn('putInt("uidt_attempt", 0)', self.bridge)

    def test_capture_bottleneck_metrics_measure_idle_receive_and_disk_persist_time(self):
        capture = method_body(self.bridge, "private static void captureAndExportRange(")
        hook = method_body(self.bridge, "public static void captureEnrichedAudioChunk(")
        for metric in ("idleWaitMs", "getNextChunkMs", "persistMs", "charsPerMinute",
                       "idlePercent", "receivePercent", "persistPercent",
                       "playback_bottleneck_sample"):
            self.assertIn(metric, capture)
        self.assertIn("totalPersistMs", hook)
        self.assertIn("totalPersistBytes", hook)
        self.assertIn("playback_capture_window_complete", capture)

    def test_m4b_storage_preflight_preserves_source_quality(self):
        self.assertIn("requireStorageSpace(output.getParentFile(), totalDurationMs)", self.assembler)
        self.assertIn("new StatFs(outputDirectory.getAbsolutePath()).getAvailableBytes()", self.assembler)
        self.assertIn('.append(" -b:a 128k")', self.assembler)
        self.assertNotIn("-ac 1 -ar 24000", self.assembler)
        self.assertIn("Not enough free storage to assemble and publish", self.assembler)

    def test_m4b_and_download_publication_are_verified(self):
        copy = method_body(self.bridge, "private static Uri copyToDownloads(")
        self.assertIn("expectedBytes", copy)
        self.assertIn("getStatSize", copy)
        self.assertIn("IS_PENDING", copy)
        self.assertIn("published <= 0", copy)
        self.assertIn("delete(uri", copy)
        self.assertIn("FFprobe could not verify", self.assembler)
        self.assertIn("outputChapters.length() != total", self.assembler)

    def test_audio_trimming_prefers_explicit_character_start_times(self):
        chapter = method_body(self.bridge, "private static ChapterResult exportChapter(")
        boundary = method_body(self.bridge, "private static long alignedBoundaryMs(")
        self.assertIn('findAlignmentArray(alignment, "charStartTimesMs")', boundary)
        self.assertIn("starts.getLong(charIndex)", boundary)
        self.assertIn("alignedDurationMs(durations, 0, charIndex)", boundary)
        self.assertIn("alignedBoundaryMs(alignment, durations, fromChar)", chapter)
        self.assertIn("alignedBoundaryMs(alignment, durations, toChar)", chapter)
        self.assertIn("frameIndex.byteOffsetAtMillis(fromTimeMs)", chapter)
        self.assertIn("frameIndex.byteOffsetAtMillis(toTimeMs)", chapter)

    def test_zero_timing_is_allowed_only_when_chunk_belongs_to_one_chapter(self):
        chapter = method_body(self.bridge, "private static ChapterResult exportChapter(")
        self.assertIn("boolean wholeChunk = overlapStart == chunk.position && overlapEnd == chunkEnd", chapter)
        self.assertIn("if (!wholeChunk)", chapter)
        self.assertIn("Cannot split a chapter boundary inside", chapter)
        self.assertIn("wholeChunk || toChar >= chars.length()", chapter)
        self.assertIn("frameIndex.durationMicros() / 1000L", chapter)
        self.assertIn("segmentDurationMs <= 0L", chapter)

    def test_collapsed_optional_start_times_fall_back_to_character_durations(self):
        chapter = method_body(self.bridge, "private static ChapterResult exportChapter(")
        self.assertIn("if (toTimeMs <= fromTimeMs)", chapter)
        self.assertIn("fromTimeMs = alignedDurationMs(durations, 0, fromChar)", chapter)
        self.assertIn("toTimeMs = alignedDurationMs(durations, 0, toChar)", chapter)
        boundary = method_body(self.bridge, "private static long alignedBoundaryMs(")
        self.assertIn("previousDuration > 0L && start == previous", boundary)
        self.assertIn("Non-advancing character start times.", boundary)

    def test_chapters_are_checkpointed_incrementally(self):
        capture = method_body(self.bridge, "private static void captureAndExportRange(")
        self.assertIn("exportChapter", capture)
        self.assertIn("writeChapterSidecar", capture)
        self.assertIn("pruneChunksBefore", capture)
        self.assertIn("onRangeStarted", capture)
        self.assertIn("MAX_CAPTURE_SESSION_CHARS", capture)
        self.assertIn("sessionStart = Math.min(rangeEnd, capturedUntil)", capture)
        self.assertIn("playback_capture_window_complete", capture)
        self.assertLess(capture.index("getNextChunk.invoke(session)"),
                        capture.index("if (capturedUntil >= sessionEnd)"))
        self.assertIn("while (chapterCursor < chapters.size()", capture)
        export = method_body(self.bridge, "private static File exportPlaybackBook(")
        self.assertIn("captureAndExportRange", export)
        self.assertIn("verifyExistingChapter", export)
        self.assertIn("Chapter character ranges overlap", export)


if __name__ == "__main__":
    unittest.main(verbosity=2)
