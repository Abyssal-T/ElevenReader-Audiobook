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
