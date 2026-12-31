package com.miyu.backend.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static com.miyu.backend.storage.PrivateFileStorage.Backend.LOCAL;
import static com.miyu.backend.storage.PrivateFileStorage.Backend.MINIO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 保留同前缀对象，拒绝把目录、链接或未启用的私桶当作可清理的本地原件。 */
class DestructionStorageTests {
    @TempDir Path temp;

    @Test
    void onlyExactRegularObjectCanBeRemovedAndConfirmedAgain() throws Exception {
        Path folder = Files.createDirectory(temp.resolve("store"));
        var storage = new PrivateFileStorage(folder,"");
        UUID key = UUID.randomUUID();
        Path other = Files.writeString(folder.resolve(key+"-extra"),"合成对照");
        Path object = folder.resolve(key.toString());
        Files.createDirectory(object);
        assertThatThrownBy(() -> storage.eraseCiphertext(LOCAL,key)).isInstanceOf(IllegalStateException.class);
        assertThat(object).isDirectory();
        Files.delete(object);
        Files.createSymbolicLink(object,other);
        assertThatThrownBy(() -> storage.eraseCiphertext(LOCAL,key)).isInstanceOf(IllegalStateException.class);
        assertThat(object).isSymbolicLink();
        Files.delete(object);
        Files.writeString(object,"合成目标");
        assertThat(storage.hasCiphertext(LOCAL,key)).isTrue();
        assertThatThrownBy(() -> storage.eraseCiphertext(MINIO,key)).isInstanceOf(IllegalStateException.class);
        assertThat(object).isRegularFile();
        storage.eraseCiphertext(LOCAL,key);
        storage.eraseCiphertext(LOCAL,key);
        assertThat(storage.hasCiphertext(LOCAL,key)).isFalse();
        assertThat(Files.readString(other)).isEqualTo("合成对照");
    }

    @Test
    void replacingRootWithLinkCannotChangeCleanupDestination() throws Exception {
        var root = temp.resolve("private");
        var other = Files.createDirectory(temp.resolve("outside"));
        UUID key = UUID.randomUUID();
        var sentinel = Files.writeString(other.resolve(key.toString()),"本轮不应触碰");
        var storage = new PrivateFileStorage(root,"");
        assertThatThrownBy(() -> storage.hasCiphertext(LOCAL,key)).isInstanceOf(IllegalStateException.class);
        Files.createSymbolicLink(root,other);
        assertThatThrownBy(() -> storage.eraseCiphertext(LOCAL,key)).isInstanceOf(IllegalStateException.class);
        assertThat(Files.readString(sentinel)).isEqualTo("本轮不应触碰");
    }
}
