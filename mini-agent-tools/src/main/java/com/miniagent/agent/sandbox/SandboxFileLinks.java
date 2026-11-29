package com.miniagent.agent.sandbox;

import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinNT;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.util.Locale;

/** Verifies that copied workspace inputs are not aliases for files outside the workspace. */
final class SandboxFileLinks {
    private static final int FILE_STANDARD_INFO_CLASS = 1;

    private SandboxFileLinks() { }

    static void requireSingleLink(Path file) throws IOException {
        long links;
        try {
            Object value = Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            if (!(value instanceof Number number)) throw new IOException("sandbox filesystem returned an invalid hard-link count");
            links = number.longValue();
        } catch (UnsupportedOperationException | IllegalArgumentException unsupportedUnixLinkCount) {
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"))
                throw new IOException("sandbox cannot verify workspace hard-link isolation on this filesystem", unsupportedUnixLinkCount);
            links = windowsLinkCount(file);
        }
        if (links != 1) throw new SecurityException("sandbox does not accept hard-linked input files");
    }

    private static long windowsLinkCount(Path file) throws IOException {
        Kernel32 kernel = Kernel32.INSTANCE;
        WinNT.HANDLE handle = kernel.CreateFile(file.toAbsolutePath().normalize().toString(),
                WinNT.FILE_READ_ATTRIBUTES,
                WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE,
                null, WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
        if (handle == null || handle.getPointer() == null
                || handle.getPointer().equals(WinBase.INVALID_HANDLE_VALUE.getPointer()))
            throw new IOException("Windows could not open workspace input to verify its hard-link count; error=" + kernel.GetLastError());
        try {
            WinBase.FILE_STANDARD_INFO info = new WinBase.FILE_STANDARD_INFO();
            if (!kernel.GetFileInformationByHandleEx(handle, FILE_STANDARD_INFO_CLASS, info.getPointer(),
                    new WinDef.DWORD(info.size())))
                throw new IOException("Windows could not read workspace input link metadata; error=" + kernel.GetLastError());
            info.read();
            if (info.Directory) throw new IOException("sandbox workspace input changed from a file to a directory");
            if (info.NumberOfLinks < 1) throw new IOException("Windows returned an invalid workspace hard-link count");
            return info.NumberOfLinks;
        } finally {
            kernel.CloseHandle(handle);
        }
    }
}
