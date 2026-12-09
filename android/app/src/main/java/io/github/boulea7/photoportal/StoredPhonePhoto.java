package io.github.boulea7.photoportal;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** The original must survive the sender closing its page immediately after the transfer receipt. */
final class StoredPhonePhoto {
    static HeldPhonePhoto.Frame save(File root, String room, JSONObject receipt, byte[] bytes, long generation)
            throws IOException, JSONException {
        JSONObject state = receipt.getJSONObject("state");
        JSONObject source = state.getJSONObject("photo");
        String id = RelayApi.id(source.getString("id"));
        if (source.getInt("bytes") != bytes.length) throw new IOException("照片大小与接收回执不一致");
        Path directory = new File(root, RelayApi.id(room) + "_" + id).toPath();
        Files.createDirectories(directory);
        Path original = directory.resolve("image");
        if (!Files.isRegularFile(original)) {
            Path temporary = Files.createTempFile(directory, "receive-", ".part");
            try {
                Files.write(temporary, bytes);
                Files.move(temporary, original, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temporary); }
        }
        PortalPhoto photo = new PortalPhoto(id, source.optString("title", "手机照片"), original.toString(), null,
                false, generation, id);
        return new HeldPhonePhoto.Frame(photo, receipt.getLong("seq"), state);
    }
}
