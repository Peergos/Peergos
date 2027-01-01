package peergos.server.util;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** What a program writes, creates or moves stays in memory for a while, and a power cut loses it unless it has been
 *  forced to the disk (fsync). The contents of a file and its name in a folder are forced separately.
 */
public class Disk {

    public static void forceContents(Path file) throws IOException {
        // opened for writing, as Windows doesn't flush a file that is only open for reading, and Java doesn't say so
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    /** In one go, as Windows takes much longer when the file is opened again to force it */
    public static void writeAndForce(Path file, byte[] contents) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file.toFile())) {
            out.write(contents);
            out.getChannel().force(true);
        }
    }

    /** Forces the names in a folder, such as that of a file just moved there, where the system can */
    public static void forceNames(Path folder) {
        try (FileChannel channel = FileChannel.open(folder, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            // Windows can't open a folder, and nor can every file system force one
        }
    }
}
