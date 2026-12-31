package app.elevenreader.fingerprints

import app.morphe.patcher.Fingerprint

/** ReadAloudSession page-flow collector: receives decoded Audio and Alignment events. */
internal object ReadAloudSessionPageEventEmitFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/usecase/ReadAloudSession\$streamPage\$2;",
    name = "emit",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "Lio/elevenlabs/domain/services/TextStreamEvent;",
        "Ljz1;"
    )
)

/** Page generation entry; the first parameter is the page index. */
internal object ReadAloudSessionStreamPageFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/usecase/ReadAloudSession;",
    name = "streamPage",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "I", "Ljava/lang/String;", "Ljava/lang/String;", "Ljava/lang/String;",
        "Ljava/lang/String;", "Ljz1;"
    )
)

/** The app's document reader provides a chapter model and page list to adoptRead. */
internal object DocumentReadAloudViewModelAdoptReadFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/readaloud/DocumentReadAloudViewModel;",
    name = "adoptRead",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "Lio/elevenlabs/readerapp/ui/screens/authenticated/readaloud/ChapterContent;",
        "Ljava/util/List;", "I", "Ljava/lang/String;", "Ljava/lang/String;",
        "Ljava/lang/String;", "I", "Z", "Ljz1;"
    )
)

/** Audio payload from the read-aloud collector; the boolean is isModerated, not end-of-stream. */
internal object TextStreamEventAudioGetMp3Fingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/services/TextStreamEvent\$Audio;",
    name = "getMp3",
    returnType = "[B",
    parameters = listOf()
)
internal object TextStreamEventAudioGetStreamIdFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/services/TextStreamEvent\$Audio;",
    name = "getStreamId",
    returnType = "Ljava/lang/String;",
    parameters = listOf()
)
internal object TextStreamEventAudioIsModeratedFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/services/TextStreamEvent\$Audio;",
    name = "isModerated",
    returnType = "Z",
    parameters = listOf()
)

/** The flow's explicit completion event is separate from individual audio chunks. */
internal object TextStreamEventCompletedFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/services/TextStreamEvent\$Completed;",
    name = "<init>",
    returnType = "V",
    parameters = listOf()
)
internal object TextStreamEventAlignmentGetCharsFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/services/TextStreamEvent\$Alignment;",
    name = "getChars",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)
internal object TextStreamEventAlignmentGetStartTimesFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/services/TextStreamEvent\$Alignment;",
    name = "getStartTimesMs",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)
internal object TextStreamEventAlignmentGetDurationsFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/services/TextStreamEvent\$Alignment;",
    name = "getDurationsMs",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)
