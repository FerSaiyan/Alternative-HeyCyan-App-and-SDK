package com.fersaiyan.cyanbridge.glasses.offlineauth

 



data class AuthResponse(val opcode: Int, val payload: ByteArray) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is AuthResponse && opcode == other.opcode && payload.contentEquals(other.payload))

    override fun hashCode(): Int = 31 * opcode + payload.contentHashCode()
}

 





interface GlassesAuthTransport {

     
    fun isConnected(): Boolean

     



    suspend fun send(frame: ByteArray): AuthResponse

     



    fun onPromptFrontButton() {}
}
