package com.chatdemo.deepseek;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * 把网页里导出的文件（ZIP 等）落到用户能找到的地方。
 *
 * API 29+ 走 MediaStore，文件直接出现在系统的「下载」里，不需要任何运行时权限；
 * 更低版本没有免权限的公共下载目录（WRITE_EXTERNAL_STORAGE 需弹权限），
 * 就退到 App 自己的外部下载目录，并把这个完整路径提示给用户。
 */
final class FileSaver {
    private FileSaver() {
    }

    static String saveToDownloads(Context ctx, String name, String mime, byte[] data) throws IOException {
        if (mime == null || mime.isEmpty()) {
            mime = "application/octet-stream";
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("无法在下载目录创建文件");
            }
            OutputStream os = null;
            try {
                os = ctx.getContentResolver().openOutputStream(uri);
                if (os == null) {
                    throw new IOException("无法写入下载文件");
                }
                os.write(data);
                os.flush();
            } finally {
                if (os != null) {
                    try {
                        os.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            ContentValues finished = new ContentValues();
            finished.put(MediaStore.MediaColumns.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, finished, null, null);
            return "已保存到「下载」：" + name;
        }

        File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) {
            dir = ctx.getFilesDir();
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("目录不可写");
        }
        File out = new File(dir, name);
        FileOutputStream fos = new FileOutputStream(out);
        try {
            fos.write(data);
            fos.flush();
        } finally {
            fos.close();
        }
        return "已保存：" + out.getAbsolutePath();
    }
}
