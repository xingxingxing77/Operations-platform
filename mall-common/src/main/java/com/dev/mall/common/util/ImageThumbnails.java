package com.dev.mall.common.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

/**
 * 缩略图变体的生成与键规则（P-10/缩略图 (a) 共用，会员上传口与后台上传口同口径）。
 *
 * <p>MinIO **不做按需处理** ⇒ 任何"缩略图变体"都必须是桶里另存的一份对象（后缀进键），
 * 键沿用库内既有先例 {@code <原key>!cc_<w>x<h>.<ext>}（取证见 {@code docs/frontend/app.md}「媒体缩略图变体」节）。
 * 只用 JDK {@code javax.imageio}，⛔ 不引图像处理依赖。
 */
public final class ImageThumbnails {

    private static final Logger LOGGER = LoggerFactory.getLogger(ImageThumbnails.class);

    private ImageThumbnails() {
    }

    /** 变体键：`<原key>!cc_<w>x<h>.<ext>`（与库内先例同构）。 */
    public static String variantKey(String originalKey, int w, int h, String ext) {
        return originalKey + "!cc_" + w + "x" + h + "." + ext;
    }

    /** 缩放至覆盖 w×h 后居中裁剪；读/写不了的格式返回 null（调用方据此跳过变体、不影响原图）。 */
    public static byte[] coverCrop(byte[] src, String ext, int w, int h) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(src));
            if (img == null) {
                return null;
            }
            double scale = Math.max((double) w / img.getWidth(), (double) h / img.getHeight());
            int sw = Math.max(w, (int) Math.ceil(img.getWidth() * scale));
            int sh = Math.max(h, (int) Math.ceil(img.getHeight() * scale));
            BufferedImage scaled = new BufferedImage(sw, sh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = scaled.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, 0, 0, sw, sh, null);
            g.dispose();
            BufferedImage out = scaled.getSubimage((sw - w) / 2, (sh - h) / 2, w, h);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (!ImageIO.write(out, ext, bos)) {
                return null;
            }
            return bos.toByteArray();
        } catch (Exception e) {
            LOGGER.warn("缩略图生成失败（跳过变体，不影响原图）ext={} 异常类型:{}", ext, e.getClass().getName());
            return null;
        }
    }
}
