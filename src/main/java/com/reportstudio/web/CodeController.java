package com.reportstudio.web;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.oned.Code128Writer;
import com.google.zxing.qrcode.QRCodeWriter;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;

@Service
class CodeImageService {
    byte[] png(String type, String text) {
        if (text == null || text.isBlank() || text.length() > 200) {
            throw new IllegalArgumentException("编码内容需在 1 到 200 个字符之间");
        }
        try {
            BitMatrix matrix = "barcode".equals(type)
                    ? new Code128Writer().encode(text, BarcodeFormat.CODE_128, 280, 80)
                    : new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 180, 180);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MatrixToImageWriter.writeToStream(matrix, "PNG", out);
            return out.toByteArray();
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("条码只支持英文、数字和常用符号");
        } catch (Exception ex) {
            throw new IllegalArgumentException("生成编码失败");
        }
    }
}

@RestController
class CodeController {
    private final CodeImageService codes;

    CodeController(CodeImageService codes) {
        this.codes = codes;
    }

    @GetMapping(value = "/api/codes", produces = MediaType.IMAGE_PNG_VALUE)
    ResponseEntity<byte[]> code(@RequestParam(defaultValue = "qr") String type, @RequestParam String text) {
        String kind = "barcode".equals(type) ? "barcode" : "qr";
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(codes.png(kind, text));
    }
}
