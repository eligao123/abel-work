package org.mobileagent.v2.app.chat

internal sealed interface ChatGraphicState<out T> {
    data object Loading : ChatGraphicState<Nothing>
    data object OrdinaryCode : ChatGraphicState<Nothing>
    data class Failed(val reason: GraphicFailure) : ChatGraphicState<Nothing>
    data class Preview<T>(val image: T) : ChatGraphicState<T>
    data class Source<T>(val image: T) : ChatGraphicState<T>

    fun finish(result: ChatGraphicState<@UnsafeVariance T>): ChatGraphicState<T> =
        if (this == Loading && result != Loading) result else this

    fun toggle(): ChatGraphicState<T> = when (this) {
        is Preview -> Source(image)
        is Source -> Preview(image)
        else -> this
    }
}
