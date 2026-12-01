package dev.nightjar.mast.alerts.settings

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import dev.nightjar.mast.alerts.settings.proto.AlertSettingsProto
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Proto DataStore serializer. An empty file reads as the default settings. */
internal object AlertSettingsSerializer : Serializer<AlertSettingsProto> {

    override val defaultValue: AlertSettingsProto = AlertSettingsMapper.toProto(AlertSettings())

    override suspend fun readFrom(input: InputStream): AlertSettingsProto {
        val bytes = input.readBytes()
        if (bytes.isEmpty()) return defaultValue
        return try {
            AlertSettingsProto.ADAPTER.decode(bytes)
        } catch (e: IOException) {
            throw CorruptionException("The alert settings file cannot be read.", e)
        } catch (e: RuntimeException) {
            throw CorruptionException("The alert settings file holds bad data.", e)
        }
    }

    override suspend fun writeTo(t: AlertSettingsProto, output: OutputStream) {
        output.write(AlertSettingsProto.ADAPTER.encode(t))
    }
}
