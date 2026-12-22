package com.j4k.leafhost;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.util.List;
import java.util.Map;

/**
 * Go bot support: runs a prebuilt Android Go binary supplied by the
 * user (named bot, main or app in the bot folder, or the chosen entry
 * file). There is no Go compiler on the phone, so main.go source alone
 * cannot run; LeafHost says so formally with the exact cross-compile
 * command instead of faking it.
 *
 * Execution mechanism: Android 10+ with targetSdk 29+ blocks execve
 * of files in writable app storage (W^X), so the binary in the bot
 * folder cannot be executed directly. It is launched through the
 * system dynamic linker (/system/bin/linker64, or linker on 32-bit),
 * which the kernel executes and which then maps the ELF binary -
 * the same system_linker_exec mechanism the Google Play build of
 * Termux uses. The binary must therefore be a position-independent
 * Android executable (ET_DYN, PT_INTERP /system/bin/linker64), which
 * is what GOOS=android produces; a desktop linux/arm64 build is
 * ET_EXEC with a glibc interpreter and is rejected here with a clear
 * message before launch. Note: CGO_ENABLED=0 Go binaries use the
 * pure-Go DNS resolver, which fails on Android (no /etc/resolv.conf);
 * build with CGO_ENABLED=1 and the Android NDK clang for working DNS
 * in bots that call Telegram/Discord by hostname.
 */
public final class GoRunner {
    private GoRunner() {}

    public static final String BUILD_GUIDANCE =
            "Build it on a computer with the Android NDK, then import "
            + "the binary as a file named bot (or zip it with your "
            + "project):\n"
            + "CGO_ENABLED=1 GOOS=android GOARCH=arm64 "
            + "CC=<ndk>/toolchains/llvm/prebuilt/linux-x86_64/bin/"
            + "aarch64-linux-android26-clang "
            + "go build -buildmode=pie -o bot .\n"
            + "Use GOARCH=arm (armeabi-v7a), amd64 (x86_64) or 386 "
            + "(x86) with the matching NDK clang for other devices. "
            + "CGO is required for DNS on Android.";

    public static boolean isAlive(String botId) {
        return NativeBotProcess.isAlive(botId);
    }

    public static void stop(BotStore.Bot bot) {
        NativeBotProcess.stop(bot.id);
    }

    /** Prebuilt binary in the bot folder, or null for source-only. */
    static File binaryFile(BotStore.Bot bot) {
        if (bot.entry != null && !bot.entry.isEmpty()
                && !bot.entry.toLowerCase().endsWith(".go")) {
            File f = new File(bot.dir, bot.entry);
            if (f.isFile() && isElf(f)) return f;
        }
        for (String name : new String[]{"bot", "main", "app", "bot.bin",
                "main.bin", "bin/bot", "bin/main"}) {
            File f = new File(bot.dir, name);
            if (f.isFile() && isElf(f)) return f;
        }
        // Any other ELF file at the project root can be the binary.
        File[] kids = bot.dir.listFiles();
        if (kids != null) {
            for (File k : kids) {
                if (k.isFile() && isElf(k)
                        && !k.getName().toLowerCase().endsWith(".so")) {
                    return k;
                }
            }
        }
        return null;
    }

    public static boolean hasBinary(BotStore.Bot bot) {
        return binaryFile(bot) != null;
    }

    static boolean isElf(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] magic = new byte[4];
            return in.read(magic) == 4
                    && magic[0] == 0x7f && magic[1] == 'E'
                    && magic[2] == 'L' && magic[3] == 'F';
        } catch (Exception e) {
            return false;
        }
    }

    /** ELF header facts: {e_type, e_machine, is64Bit} or null. */
    static int[] elfHeader(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] h = new byte[20];
            int read = 0;
            while (read < h.length) {
                int n = in.read(h, read, h.length - read);
                if (n < 0) break;
                read += n;
            }
            if (read < 20 || h[0] != 0x7f || h[1] != 'E') return null;
            int elfClass = h[4]; // 1 = 32-bit, 2 = 64-bit
            boolean littleEndian = h[5] != 2;
            int type = u16(h, 16, littleEndian);
            int machine = u16(h, 18, littleEndian);
            return new int[]{type, machine, elfClass == 2 ? 1 : 0};
        } catch (Exception e) {
            return null;
        }
    }

    private static int u16(byte[] h, int off, boolean littleEndian) {
        return littleEndian
                ? (h[off] & 0xff) | ((h[off + 1] & 0xff) << 8)
                : ((h[off] & 0xff) << 8) | (h[off + 1] & 0xff);
    }

    /** Expected ELF e_machine for the device's primary ABI, 0 unknown. */
    static int expectedMachine() {
        String abi = Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "";
        if ("arm64-v8a".equals(abi)) return 183;   // EM_AARCH64
        if ("armeabi-v7a".equals(abi)) return 40;  // EM_ARM
        if ("x86_64".equals(abi)) return 62;       // EM_X86_64
        if ("x86".equals(abi)) return 3;           // EM_386
        return 0;
    }

    static String machineName(int machine) {
        if (machine == 183) return "arm64-v8a";
        if (machine == 40) return "armeabi-v7a";
        if (machine == 62) return "x86_64";
        if (machine == 3) return "x86";
        return "machine " + machine;
    }

    /**
     * Launch under BotEngine's single-instance claim. Source-only and
     * wrong-format binaries fail formally with build guidance.
     */
    public static boolean start(Context c, BotStore.Bot bot, long generation) {
        File binary = binaryFile(bot);
        if (binary == null) {
            String msg = "Go source cannot be compiled on this phone. "
                    + BUILD_GUIDANCE;
            LogStore.add(bot.id, "ERROR", msg);
            BotEngine.state(bot.id).lastError = msg;
            return false;
        }
        int[] header = elfHeader(binary);
        if (header == null) {
            String msg = "The Go binary " + binary.getName()
                    + " is not a readable ELF file. " + BUILD_GUIDANCE;
            LogStore.add(bot.id, "ERROR", msg);
            BotEngine.state(bot.id).lastError = msg;
            return false;
        }
        if (header[0] != 3) { // ET_DYN required; ET_EXEC = desktop build
            String msg = "This Go binary is not an Android PIE executable "
                    + "(it looks like a desktop Linux build, which "
                    + "Android's linker refuses). " + BUILD_GUIDANCE;
            LogStore.add(bot.id, "ERROR", msg);
            BotEngine.state(bot.id).lastError = msg;
            return false;
        }
        int expected = expectedMachine();
        if (expected != 0 && header[1] != expected) {
            String msg = "This Go binary is built for "
                    + machineName(header[1]) + " but this device is "
                    + machineName(expected) + ". Rebuild for this "
                    + "architecture. " + BUILD_GUIDANCE;
            LogStore.add(bot.id, "ERROR", msg);
            BotEngine.state(bot.id).lastError = msg;
            return false;
        }
        boolean is64 = header[2] == 1;
        String linker = is64 ? "/system/bin/linker64" : "/system/bin/linker";
        if (!new File(linker).exists()) {
            String msg = "System linker " + linker + " was not found on "
                    + "this device, so the Go binary cannot be launched.";
            LogStore.add(bot.id, "ERROR", msg);
            BotEngine.state(bot.id).lastError = msg;
            return false;
        }
        Map<String, String> env = NativeBotProcess.baseEnv(c, bot);
        env.put("SSL_CERT_DIR", "/system/etc/security/cacerts");
        List<String> command = NativeBotProcess.command(
                linker, binary.getAbsolutePath());
        return NativeBotProcess.start(c, bot, generation, command, env,
                "Go", null);
    }
}
