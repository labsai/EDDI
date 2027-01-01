package ai.labs.eddi.engine.attachments.blob;

import java.io.IOException;

/**
 * A stored object exists, but a part of its bytes is missing: reading it again
 * changes nothing.
 *
 * @since 6.8.0
 */
public class BlobDamagedException extends IOException {

    public BlobDamagedException(String message) {
        super(message);
    }
}
