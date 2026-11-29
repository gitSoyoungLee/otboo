package com.codeit.weatherwear.global.processor;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import net.coobird.thumbnailator.util.Configurations;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class ImageProcessorImplTest {

  private final ImageProcessorImpl imageProcessor = new ImageProcessorImpl();

  @Test
  @DisplayName("thumbnailator.properties의 디코딩 단계 축소(서브샘플링) 옵션이 클래스패스에서 읽힌다")
  void conserveMemoryOptionIsEnabled() {
    assertThat(Configurations.CONSERVE_MEMORY_WORKAROUND.getBoolean()).isTrue();
  }

  @Test
  @DisplayName("4000x3000 사진은 비율을 유지한 채 의상 썸네일 크기(600x400) 안으로 줄어든다")
  void largePhotoIsResizedWithinTargetBox() throws Exception {
    MockMultipartFile photo = new MockMultipartFile("image", "photo.jpg", "image/jpeg",
        jpeg(4000, 3000));

    ProcessedImage result = imageProcessor.process(photo, ImageProcessingType.CLOTH);

    BufferedImage thumbnail = ImageIO.read(new ByteArrayInputStream(result.bytes()));
    assertThat(thumbnail.getWidth()).isLessThanOrEqualTo(600);
    assertThat(thumbnail.getHeight()).isLessThanOrEqualTo(400);
    // 4:3 비율 유지 → 높이 400 기준이면 가로 533 전후
    assertThat((double) thumbnail.getWidth() / thumbnail.getHeight()).isBetween(1.30, 1.37);
    assertThat(result.contentType()).isEqualTo("image/jpeg");
  }

  private byte[] jpeg(int width, int height) throws Exception {
    BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = image.createGraphics();
    g.setColor(Color.ORANGE);
    g.fillRect(0, 0, width, height);
    g.setColor(Color.BLUE);
    g.fillOval(width / 4, height / 4, width / 2, height / 2);
    g.dispose();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ImageIO.write(image, "jpg", out);
    return out.toByteArray();
  }
}
