package com.testingbot.tunnel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Warnings for credential files that other users on the machine can read. */
class CredentialFilesTest {

    @TempDir
    Path dir;

    private final List<String> warnings = new ArrayList<>();
    private final Handler capture = new Handler() {
        private final SimpleFormatter formatter = new SimpleFormatter();

        @Override
        public void publish(LogRecord record) {
            warnings.add(formatter.formatMessage(record));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private final Logger logger = Logger.getLogger(CredentialFiles.class.getName());

    @BeforeEach
    void posixOnly() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
                "file modes are POSIX; Windows uses ACLs this does not interpret");
        logger.addHandler(capture);
    }

    @AfterEach
    void detach() {
        logger.removeHandler(capture);
    }

    private Path file(String name, String content, String mode) throws Exception {
        Path file = dir.resolve(name);
        Files.writeString(file, content);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode));
        return file;
    }

    @Test
    void aWorldReadableDotfileIsWarnedAbout() throws Exception {
        Path dotfile = file(".testingbot", "key:secretvalue\n", "rw-r--r--");

        assertThat(CredentialFiles.warnIfReadableByOthers(dotfile, "your TestingBot key and secret"))
                .isTrue();
        assertThat(warnings).singleElement().asString()
                .contains("chmod 600")
                .contains("rw-r--r--")
                .doesNotContain("secretvalue");
    }

    @Test
    void groupReadableIsWarnedAboutToo() throws Exception {
        Path dotfile = file(".testingbot", "key:secret\n", "rw-r-----");
        assertThat(CredentialFiles.readableByOthers(dotfile)).contains("rw-r-----");
    }

    @Test
    void anOwnerOnlyFileIsNot() throws Exception {
        Path dotfile = file(".testingbot", "key:secret\n", "rw-------");

        assertThat(CredentialFiles.warnIfReadableByOthers(dotfile, "x")).isFalse();
        assertThat(warnings).isEmpty();
    }

    @Test
    void aMissingFileSaysNothing() {
        assertThat(CredentialFiles.readableByOthers(dir.resolve("absent"))).isEmpty();
    }

    @Test
    void aConfigFileWithASecretIsWarnedAboutAndNamesTheKeysNotTheValues() throws Exception {
        Path config = file("tunnel.properties",
                "client-key=abc\nclient-secret=S3cretValue\nproxy-userpwd=alice:Pw\nse-port=4446\n",
                "rw-r--r--");

        assertThat(ConfigFile.warnIfCredentialsExposed(config)).isTrue();
        assertThat(warnings).singleElement().asString()
                .contains("client-secret, proxy-userpwd")
                .doesNotContain("S3cretValue")
                .doesNotContain("alice:Pw");
    }

    @Test
    void aConfigFileWithoutCredentialsIsNotWarnedAbout() throws Exception {
        // Ordinary settings have no reason to be hidden.
        Path config = file("tunnel.properties", "se-port=4446\nnocache=true\n", "rw-r--r--");

        assertThat(ConfigFile.warnIfCredentialsExposed(config)).isFalse();
        assertThat(warnings).isEmpty();
    }
}
