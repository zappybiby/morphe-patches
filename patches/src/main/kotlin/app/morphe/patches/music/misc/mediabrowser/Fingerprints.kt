/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3341
 *
 * Original hard forked code:
 * https://github.com/ReVanced/revanced-patches/commit/724e6d61b2ecd868c1a9a37d465a688e83a74799
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to Morphe contributions.
 */

package app.morphe.patches.music.misc.mediabrowser

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterImmediately
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.checkCast
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.opcode
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode

private const val SINGLE_COLUMN_BROWSE = 58_173_949L
private const val GRID_PHONE_BROWSE_ITEM_PRESENT_FLAG = 0x40000L
private const val NEXT_COMMAND_PRESENT_FLAG = 0x1L
private const val RELOAD_COMMAND_PRESENT_FLAG = 0x2L

/**
 * Matches the constructor that stores an Android Auto item's ID, title, and artwork.
 * Used to locate creation of the Playlists link and YTM's artwork conversion.
 */
internal val MEDIA_DESCRIPTION_CONSTRUCTOR_CALL = methodCall(
    definingClass = "Landroid/support/v4/media/MediaDescriptionCompat;",
    name = "<init>",
    returnType = "V",
    parameters = listOf(
        "Ljava/lang/String;",
        "Ljava/lang/CharSequence;",
        "Ljava/lang/CharSequence;",
        "Ljava/lang/CharSequence;",
        "Landroid/graphics/Bitmap;",
        "Landroid/net/Uri;",
        "Landroid/os/Bundle;",
        "Landroid/net/Uri;"
    )
)

// MusicBrowserService startup

/**
 * Initializes MusicBrowserService, which serves YTM's pages and search results to media clients.
 * Its startup code gives the patch access to the generated component that holds the provider fields.
 */
internal object MusicBrowserServiceOnCreateFingerprint : Fingerprint(
    name = "onCreate",
    returnType = "V",
    parameters = emptyList(),
    filters = listOf(
        methodCall(
            name = "generatedComponent",
            parameters = emptyList(),
            returnType = "Ljava/lang/Object;"
        ),
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "Lcom/google/android/apps/youtube/music/mediabrowser/MusicBrowserService;"
        )
    )
)

/**
 * Finds the provider field and getter for YouTube Music's phone browse client, search client, or car settings controller.
 * The patch repeats that lookup in `MusicBrowserService.onCreate` to pass the object to the extension.
 */
internal fun dependencyProviderFingerprint(
    dependencyType: String,
    providerReaderClass: String? = null,
) = Fingerprint(
    definingClass = providerReaderClass,
    filters = listOf(
        fieldAccess(opcode = Opcode.IGET_OBJECT),
        methodCall(
            parameters = emptyList(),
            returnType = "Ljava/lang/Object;",
            opcodes = listOf(Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE),
            location = MatchAfterImmediately()
        ),
        opcode(Opcode.MOVE_RESULT_OBJECT, location = MatchAfterImmediately()),
        checkCast(dependencyType, location = MatchAfterImmediately())
    )
)

// Locate YTM's phone request clients and browse methods

/** Creates a request for the phone's Library, Home, or a playlist. */
internal object CreatePhoneBrowseRequestFingerprint : Fingerprint(
    returnType = "L",
    parameters = listOf("L"),
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            type = "Ljava/lang/String;"
        ),
        // FEmusic_home identifies the phone's Home page; YTM compares it with the browse ID read above.
        string("FEmusic_home", location = MatchAfterImmediately())
    ),
    // apply(Object) also compares FEmusic_home, but returns a Boolean with declared type Object.
    // Exclude it to select the method that creates the browse request.
    custom = { method, _ -> method.returnType != "Ljava/lang/Object;" }
)

/**
 * Playlist search creates a browse request, sets its browse ID and empty tracking data, then sends it.
 * The phone browse bridge reuses these four methods with the requested browse ID.
 */
internal object PhoneBrowseRequestCallsFingerprint : Fingerprint(
    filters = listOf(
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            parameters = emptyList(),
            returnType = "L"
        ),
        opcode(Opcode.MOVE_RESULT_OBJECT, location = MatchAfterImmediately()),
        string("FEplaylist_filter_search", location = MatchAfterImmediately()),
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            parameters = listOf("Ljava/lang/String;"),
            returnType = "V",
            location = MatchAfterImmediately()
        ),
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            parameters = emptyList(),
            returnType = "V",
            location = MatchAfterImmediately()
        ),
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            parameters = listOf("L", "Ljava/util/concurrent/Executor;"),
            returnType = "Lcom/google/common/util/concurrent/ListenableFuture;"
        )
    )
)

/**
 * Identifies the continuation token field in the phone browse request's diagnostic string.
 * The request is the one [PhoneBrowseRequestCallsFingerprint] creates.
 */
internal object PhoneBrowseContinuationFingerprint : Fingerprint(
    definingClass = { PhoneBrowseRequestCallsFingerprint.instructionMatches.first().methodReference.returnType },
    returnType = "Ljava/lang/String;",
    parameters = emptyList(),
    strings = listOf("browseId"),
    filters = listOf(
        string("continuation"),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            type = "Ljava/lang/String;",
            location = MatchAfterWithin(2)
        )
    )
)

// Read the initial Library response; pagination has a separate parser.

/** Returns TabRenderer wrappers for phone page content, such as Library collections or playlist songs. */
internal object PhoneBrowseResponseTabsFingerprint : Fingerprint(
    accessFlags = listOf(
        AccessFlags.PUBLIC,
        AccessFlags.FINAL,
        AccessFlags.DECLARED_SYNCHRONIZED
    ),
    returnType = "L",
    parameters = emptyList(),
    filters = listOf(literal(SINGLE_COLUMN_BROWSE))
)

/** Finds readers for a phone tab's section container and its decoded renderers. */
internal object PhoneBrowseTabContentsFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("Ljava/util/List;"),
    filters = listOf(
        methodCall(definingClass = "Ljava/util/Iterator;", name = "next"),
        opcode(Opcode.MOVE_RESULT_OBJECT, location = MatchAfterImmediately()),
        opcode(Opcode.CHECK_CAST, location = MatchAfterImmediately()),
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            parameters = emptyList(),
            returnType = "L",
            location = MatchAfterImmediately()
        ),
        opcode(Opcode.MOVE_RESULT_OBJECT, location = MatchAfterImmediately()),
        opcode(Opcode.IF_EQZ, location = MatchAfterImmediately()),
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            parameters = emptyList(),
            returnType = "L",
            location = MatchAfterImmediately()
        )
    ),
    strings = listOf("swipe-to-refresh", "FEmusic_trending")
)

// Library items and pagination

/** The phone Library's refresh method; its class also parses the results of Library pagination. */
internal object HandleMusicReloadShelfEventFingerprint : Fingerprint(
    name = "handleMusicReloadShelfEvent",
    accessFlags = listOf(AccessFlags.PUBLIC),
    returnType = "V",
    parameters = listOf("L")
)

/** Reads playlist, artist, and podcast renderers from the phone's GridRenderer container. */
internal object GridRendererItemsFingerprint : Fingerprint(
    classFingerprint = HandleMusicReloadShelfEventFingerprint,
    accessFlags = listOf(AccessFlags.PRIVATE, AccessFlags.STATIC),
    returnType = "Ljava/util/List;",
    parameters = listOf("L"),
    filters = listOf(
        literal(GRID_PHONE_BROWSE_ITEM_PRESENT_FLAG),
        fieldAccess(opcode = Opcode.IGET_OBJECT, location = MatchAfterWithin(3))
    )
)

/** Returns the commands YTM uses to request more Library items or refresh the Library. */
internal object GridPaginationCommandsFingerprint : Fingerprint(
    definingClass = { GridRendererItemsFingerprint.originalMethod.definingClass },
    accessFlags = listOf(AccessFlags.PRIVATE, AccessFlags.STATIC),
    returnType = { "Ljava/util/List;" },
    parameters = { GridRendererItemsFingerprint.originalMethod.parameterTypes },
    filters = listOf(
        // These flags indicate whether pagination (NEXT) or refresh (RELOAD) commands are present.
        literal(NEXT_COMMAND_PRESENT_FLAG),
        literal(RELOAD_COMMAND_PRESENT_FLAG)
    ),
    custom = { method, _ -> method != GridRendererItemsFingerprint.originalMethod }
)

/** Extracts the Library grid returned by pagination, directly from the response or from its first section. */
internal object LibraryPaginationDecoderFingerprint : Fingerprint(
    classFingerprint = HandleMusicReloadShelfEventFingerprint,
    accessFlags = listOf(
        AccessFlags.PROTECTED,
        AccessFlags.FINAL,
        AccessFlags.BRIDGE,
        AccessFlags.SYNTHETIC
    ),
    returnType = "Ljava/lang/Object;",
    parameters = listOf("L")
)

/**
 * Gets the proto of the Library pagination response from the phone browse response
 * ([PhoneBrowseResponseTabsFingerprint]). It returns the type [LibraryPaginationDecoderFingerprint] decodes.
 */
internal object PhoneBrowseResponsePaginationProtoFingerprint : Fingerprint(
    definingClass = { PhoneBrowseResponseTabsFingerprint.originalMethod.definingClass },
    isStatic = false,
    returnType = { LibraryPaginationDecoderFingerprint.originalMethod.parameterTypes.single() },
    parameters = { emptyList() }
)

// Read the playlist browse ID from an item's command

/** Reads the BrowseEndpoint, which identifies the YTM page a command opens. */
internal fun browseEndpointFromCommandFingerprint(
    commandType: String,
    browseEndpointType: String
) = Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC),
    returnType = browseEndpointType,
    parameters = listOf(commandType)
)

// Playlist titles and artwork

/**
 * The class of Library items. It is the field read after YTM's presence check in [GridRendererItemsFingerprint].
 */
internal val phoneBrowseItemType
    get() = GridRendererItemsFingerprint.instructionMatches
        .single { match -> match.instruction.opcode == Opcode.IGET_OBJECT }
        .fieldReference
        .type

/** The Library item builder writes the title and subtitle from its first two strings. */
internal object PhoneBrowseItemTextFingerprint : Fingerprint(
    returnType = { phoneBrowseItemType },
    parameters = { listOf("Ljava/lang/String;", "Ljava/lang/String;", "Ljava/lang/String;") },
    filters = listOf(
        fieldAccess(opcode = Opcode.IPUT_OBJECT, definingClass = { phoneBrowseItemType }),
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = { phoneBrowseItemType },
            location = MatchAfterWithin(13)
        )
    )
)

/**
 * Reads an item's artwork container, decodes it, then reads the thumbnail details.
 * The second parameter is the Library item.
 * YTM has more than one phone thumbnail renderer with this code, so use it only with matchAll().
 */
internal object PhoneBrowseItemArtworkFingerprint : Fingerprint(
    returnType = "V",
    parameters = { listOf("L", phoneBrowseItemType, "I") },
    filters = listOf(
        fieldAccess(
            opcodes = listOf(Opcode.IGET_OBJECT),
            definingClass = { phoneBrowseItemType }
        ),
        methodCall(
            opcode = Opcode.INVOKE_STATIC,
            parameters = listOf("L", "L"),
            returnType = "Lj$/util/Optional;",
            location = MatchAfterWithin(4)
        ),
        methodCall(definingClass = "Lj$/util/Optional;", name = "get"),
        opcode(Opcode.MOVE_RESULT_OBJECT, location = MatchAfterImmediately()),
        opcode(Opcode.CHECK_CAST, location = MatchAfterImmediately()),
        fieldAccess(opcode = Opcode.IGET_OBJECT, location = MatchAfterImmediately())
    ),
    strings = listOf("thumbnailOverlayColor")
)

/** Decodes the artwork message containing a playlist or song's thumbnail details. */
internal fun decodeThumbnailFingerprint(thumbnailFieldType: String) = Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC),
    returnType = "Lcom/google/protobuf/MessageLite;",
    parameters = listOf(thumbnailFieldType),
    filters = listOf(
        methodCall(
            definingClass = "Lcom/google/protobuf/ExtensionRegistryLite;",
            name = "getGeneratedRegistry",
            parameters = emptyList(),
            returnType = "Lcom/google/protobuf/ExtensionRegistryLite;"
        )
    )
)

/** Creates an Android Auto item using YTM's command encoder and artwork URI converter. */
internal fun mediaDescriptionFingerprint(thumbnailDetailsType: String) = Fingerprint(
    parameters = listOf("L"),
    filters = listOf(
        methodCall(
            opcode = Opcode.INVOKE_STATIC,
            parameters = listOf("L"),
            returnType = "Ljava/lang/String;"
        ),
        fieldAccess(opcode = Opcode.IGET_OBJECT, type = thumbnailDetailsType),
        methodCall(
            opcode = Opcode.INVOKE_STATIC,
            parameters = listOf(thumbnailDetailsType),
            returnType = "Landroid/net/Uri;"
        ),
        MEDIA_DESCRIPTION_CONSTRUCTOR_CALL
    )
)

/** Converts playlist and song titles or subtitles into display text. */
internal fun formatTextFingerprint(textType: String) = Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC),
    returnType = "Landroid/text/Spanned;",
    parameters = listOf(textType, "Ljava/lang/String;")
)

// Play a selected playlist

/** YTM's playback command builder accepts a playlist ID without a song ID. */
internal fun playlistPlaybackCommandFingerprint(commandType: String) = Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "L",
    parameters = listOf(
        "Ljava/lang/String;", "Ljava/lang/String;", "I", "F",
        "Ljava/lang/String;", "Ljava/lang/String;", "Z"
    ),
    filters = listOf(
        fieldAccess(
            definingClass = commandType,
            type = commandType,
            opcode = Opcode.SGET_OBJECT
        )
    )
)

/** YTM's media browser caller and client types store the app's package name. */
internal fun mediaBrowserPackageNameField(type: String) = Fingerprint(
    definingClass = type,
    name = "<init>",
    returnType = "V",
    parameters = listOf("Ljava/lang/String;"),
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            type = "Ljava/lang/String;"
        )
    )
).instructionMatches.single().fieldReference

// Catalog and upload searches

private const val FUTURE = "Lcom/google/common/util/concurrent/ListenableFuture;"
private const val EXECUTOR = "Ljava/util/concurrent/Executor;"

/** YTM logs the query, parameters and search type from the same request. */
internal object PhoneSearchRequestFingerprint : Fingerprint(
    returnType = "Ljava/lang/String;",
    parameters = emptyList(),
    filters = listOf(
        string("query"),
        fieldAccess(opcode = Opcode.IGET_OBJECT, type = "Ljava/lang/String;", location = MatchAfterWithin(2)),
        string("params"),
        fieldAccess(opcode = Opcode.IGET_OBJECT, type = "Ljava/lang/String;", location = MatchAfterWithin(2)),
        fieldAccess(opcode = Opcode.IGET_OBJECT, type = { SearchRequestTypeFingerprint.originalClassDef.type }),
        string("musicSearchRequestType", location = MatchAfterWithin(8))
    )
)

internal object CreatePhoneSearchRequestFingerprint : Fingerprint(
    isStatic = false,
    parameters = { emptyList() },
    returnType = { PhoneSearchRequestFingerprint.originalClassDef.type }
)

/** The client reads its sender and policy immediately before submitting the search. */
internal object PhoneSearchSubmissionFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        string("executeInnerTubeSearch"),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = { CreatePhoneSearchRequestFingerprint.originalClassDef.type }
        ),
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            parameters = emptyList(),
            returnType = "L",
            location = MatchAfterImmediately()
        ),
        opcode(Opcode.MOVE_RESULT_OBJECT, location = MatchAfterImmediately()),
        methodCall(
            opcode = Opcode.INVOKE_VIRTUAL,
            parameters = listOf("L", "L", "L"),
            returnType = "V",
            location = MatchAfterImmediately()
        )
    )
)

/** The two-argument overload supplies the converter for the cancellable search. */
internal fun phoneSearchFutureFingerprint(senderClass: String) = Fingerprint(
    definingClass = senderClass,
    returnType = FUTURE,
    parameters = listOf("L", EXECUTOR),
    filters = listOf(
        fieldAccess(opcode = Opcode.SGET_OBJECT),
        methodCall(
            definingClass = "this",
            parameters = listOf("L", "L", EXECUTOR, "L"),
            returnType = FUTURE,
            location = MatchAfterWithin(4)
        )
    )
)

internal fun decodeSearchResponseFingerprint(senderType: String) = Fingerprint(
    definingClass = senderType,
    parameters = listOf("Lcom/google/protobuf/MessageLite;"),
    returnType = "Ljava/lang/Object;",
    filters = listOf(methodCall(name = "<init>", parameters = listOf("L"), opcode = Opcode.INVOKE_DIRECT))
)

/** Reads the catalog and uploaded search types assigned to a phone search request. */
internal object SearchRequestTypeFingerprint : Fingerprint(
    name = "<clinit>",
    returnType = "V",
    parameters = emptyList(),
    filters = listOf(
        string("MUSIC_SEARCH_REQUEST_TYPE_CATALOG"),
        fieldAccess(opcode = Opcode.SPUT_OBJECT, definingClass = "this"),
        string("MUSIC_SEARCH_REQUEST_TYPE_UPLOADED"),
        fieldAccess(opcode = Opcode.SPUT_OBJECT, definingClass = "this")
    )
)
