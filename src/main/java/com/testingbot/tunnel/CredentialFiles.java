package com.testingbot.tunnel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Warns when a file holding credentials can be read by other users on this machine.
 *
 * <p>{@code ~/.testingbot} holds the account key and secret, and a {@code --config} file can
 * hold the secret and proxy passwords. Both are created by hand, usually with the default umask,
 * which on most systems leaves them world-readable -- so on a shared CI runner or build host any
 * other account could read the secret. A warning rather than a refusal: refusing would stop
 * tunnels that start today, and OpenSSH-style strictness is a decision for a major version.
 *
 * <p>POSIX only. Windows protects files with ACLs that this does not interpret, so it says
 * nothing there rather than guessing.
 */
final class CredentialFiles {

    private static final Logger LOG = Logger.getLogger(CredentialFiles.class.getName());

    private CredentialFiles() {
    }

    /**
     * @return the file's permission string when its group or others may read it, otherwise
     *         empty (including when permissions cannot be determined)
     */
    static Optional<String> readableByOthers(Path file) {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
            if (permissions.contains(PosixFilePermission.GROUP_READ)
                    || permissions.contains(PosixFilePermission.OTHERS_READ)) {
                return Optional.of(PosixFilePermissions.toString(permissions));
            }
            return Optional.empty();
        } catch (UnsupportedOperationException | IOException | SecurityException unknown) {
            return Optional.empty();
        }
    }

    /**
     * Logs a warning when {@code file} is readable by other users.
     *
     * @param holds what the file contains, for the message, e.g. "your TestingBot secret"
     * @return whether a warning was logged
     */
    static boolean warnIfReadableByOthers(Path file, String holds) {
        Optional<String> permissions = readableByOthers(file);
        if (permissions.isEmpty()) {
            return false;
        }
        LOG.log(Level.WARNING, "{0} holds {1} and can be read by other users on this machine "
                + "(permissions {2}). Restrict it with: chmod 600 {0}",
                new Object[]{file.toAbsolutePath(), holds, permissions.get()});
        return true;
    }
}
