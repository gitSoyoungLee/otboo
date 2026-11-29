package com.codeit.weatherwear.domain.clothes.service;

import com.codeit.weatherwear.domain.clothes.dto.request.ClothesAttributeDto;
import com.codeit.weatherwear.domain.clothes.dto.request.ClothesCreateRequest;
import com.codeit.weatherwear.domain.clothes.dto.request.ClothesSearchRequest;
import com.codeit.weatherwear.domain.clothes.dto.request.ClothesUpdateRequest;
import com.codeit.weatherwear.domain.clothes.dto.response.ClothesDto;
import com.codeit.weatherwear.domain.clothes.entity.Attribute;
import com.codeit.weatherwear.domain.clothes.entity.Cloth;
import com.codeit.weatherwear.domain.clothes.entity.ClothType;
import com.codeit.weatherwear.domain.clothes.entity.ClothWithAttributes;
import com.codeit.weatherwear.domain.clothes.exception.attribute.AttributeNotFoundException;
import com.codeit.weatherwear.domain.clothes.exception.cloth.ClothNotFoundException;
import com.codeit.weatherwear.domain.clothes.exception.attribute.InvalidAttributeValueException;
import com.codeit.weatherwear.domain.clothes.exception.cloth.ExtractionException;
import com.codeit.weatherwear.domain.clothes.exception.cloth.NotSupportSiteException;
import com.codeit.weatherwear.domain.clothes.mapper.ClothMapper;
import com.codeit.weatherwear.domain.clothes.repository.AttributeRepository;
import com.codeit.weatherwear.domain.clothes.repository.ClothRepository;
import com.codeit.weatherwear.domain.clothes.service.parser.SiteParser;
import com.codeit.weatherwear.domain.recommendation.service.AIRecommendationService;
import com.codeit.weatherwear.domain.user.entity.User;
import com.codeit.weatherwear.domain.user.exception.UserNotFoundException;
import com.codeit.weatherwear.domain.user.repository.UserRepository;
import com.codeit.weatherwear.global.exception.s3.S3DeleteException;
import com.codeit.weatherwear.global.processor.ImageProcessingType;
import com.codeit.weatherwear.global.processor.ImageProcessor;
import com.codeit.weatherwear.global.processor.ProcessedImage;
import com.codeit.weatherwear.global.request.SortDirection;
import com.codeit.weatherwear.global.response.PageResponse;
import com.codeit.weatherwear.global.storage.ImageStorage;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import org.springframework.data.domain.Slice;
import org.springframework.retry.RetryContext;
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Recover;
import org.springframework.retry.annotation.Retryable;
import org.springframework.retry.support.RetrySynchronizationManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Slf4j
@Service
@RequiredArgsConstructor
public class ClothServiceImpl implements ClothService {

  private final ClothRepository clothRepository;
  private final AttributeRepository attributeRepository;
  private final UserRepository userRepository;
  private final ImageStorage imageStorage;
  private final ClothMapper clothMapper;
  private final List<SiteParser> siteParsers;
  private final AIRecommendationService aiRecommendationService;
  private final ImageProcessor imageProcessor;
  private final TransactionTemplate transactionTemplate;

  /**
   * 이미지를 리사이즈 후 업로드하고 저장된 객체 key를 반환한다.
   */
  private String processAndUploadImage(
      MultipartFile image,
      ImageProcessingType type
  ) {
    if (image == null || image.isEmpty()) {
      return null;
    }

    ProcessedImage processedImage =
        imageProcessor.process(image, type);

    return imageStorage.upload(processedImage);
  }

  /**
   * 의상 등록
   *
   * @param request 의상 생성 요청 DTO
   * @return 의상 DTO
   */
  // 트랜잭션은 메서드 전체가 아니라 DB 작업 구간(saveCloth)에만 건다.
  // 이미지 디코딩·리사이즈·S3 업로드(수 초)는 DB 커넥션을 잡지 않은 채로 수행한다.
  // (기존: @Transactional 안에서 처리 → 업로드 동안 커넥션 점유 → 부하 시 풀 고갈로 다른 API까지 지연)
  @Override
  public ClothesDto create(ClothesCreateRequest request, MultipartFile image) {

    log.info(
        "[Start Creating Cloth] Cloth Name: {}, Cloth Type: {}",
        request.name(),
        request.type());

    // 1) 트랜잭션 밖: 이미지가 있으면 리사이즈 후 업로드, presigned URL 생성 (DB 접근 없음)
    String thumbnailKey =
        processAndUploadImage(image, ImageProcessingType.CLOTH);
    String imageUrl =
        thumbnailKey != null
            ? imageStorage.get(thumbnailKey)
            : null;

    // 2) 트랜잭션 안: DB 작업만 짧게
    try {
      return transactionTemplate.execute(status -> saveCloth(request, thumbnailKey, imageUrl));
    } catch (RuntimeException e) {
      if (thumbnailKey != null) {
        // 업로드는 끝났는데 DB 저장이 실패하면 참조되지 않는 객체가 남는다. 정리 작업을 위해 key를 남긴다.
        log.error("[Orphan Image] Cloth save failed after upload. key={}", thumbnailKey);
      }
      throw e;
    }
  }

  private ClothesDto saveCloth(ClothesCreateRequest request, String thumbnailKey,
      String imageUrl) {
    // 사용자 조회
    User user = userRepository.findById(request.ownerId())
        .orElseThrow(() -> {
          log.warn(
              "[Fail Creating Cloth] User Not Found - OwnerId: {}",
              request.ownerId());
          return new UserNotFoundException();
        });

    Cloth cloth = Cloth.builder()
        .name(request.name())
        .clothType(request.type())
        .clothesImageUrl(thumbnailKey)
        .user(user)
        .build();

    // 요청된 속성 조회
    List<UUID> attributesIds = request.attributes().stream()
        .map(ClothesAttributeDto::definitionId)
        .toList();

    List<Attribute> attributesList =
        attributeRepository.findAllById(attributesIds);

    Map<UUID, Attribute> attrMap = attributesList.stream()
        .collect(Collectors.toMap(
            Attribute::getId,
            Function.identity()));

    // 의상에 속성 적용
    applyAttributesToCloth(
        request.attributes(),
        attrMap,
        cloth);

    Cloth savedCloth = clothRepository.save(cloth);

    log.info(
        "[Creating Cloth Completed] Id: {}, Cloth Name: {}",
        savedCloth.getId(),
        savedCloth.getName());

    aiRecommendationService.evictRecommendationCache(user);

    return clothMapper.toDto(savedCloth, imageUrl);
  }

  /**
   * 구매링크로 의상 등록
   *
   * @param url 구매 링크
   * @return 의상 DTO
   * @throws RuntimeException, IOException
   */
  @Retryable(
      maxAttempts = 3,
      backoff = @Backoff(delay = 2000),
      recover = "recover",
      retryFor = {RuntimeException.class},
      noRetryFor = {NotSupportSiteException.class}
  )
  @Override
  @Transactional
  public ClothesDto getFromUrl(String url) {
    log.info("[Start Getting Cloth From Url] URL: {}", url);
    int retryCount = Optional.ofNullable(RetrySynchronizationManager.getContext())
        .map(RetryContext::getRetryCount)
        .orElse(1);

    //지그재그일 경우 Jsoup 작동안함, Selenium 작동
    if (url.contains("zigzag.kr")) {
      SiteParser zigzagParser = siteParsers.stream()
          .filter(p -> p.supports(url))
          .findFirst()
          .orElseThrow(() -> {
            log.debug("[Fail Extracting Cloth] Not ZigZag Site - URL: {}", url);
            return new ExtractionException(url);
          });

      return zigzagParser.extract(url);
    }

    //나머지 사이트 - Jsoup
    try {
      Document document = Jsoup.connect(url)
          .timeout(15000)
          .userAgent(
              "Mozilla/5.0 (Linux; Android 6.0; Nexus 5 Build/MRA58N) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36")
          .get();

      SiteParser parser = siteParsers.stream()
          .filter(p -> p.supports(url))
          .findFirst()
          .orElseThrow(() -> {
            log.debug("[Fail Extracting Cloth] Site Not Support - URL: {}", url);
            return new NotSupportSiteException(url);
          });

      return parser.extract(document);
    } catch (IOException e) {
      log.warn("[Fail Getting Cloth From Url] Retry count: {}", retryCount);
      throw new RuntimeException(e);
    } catch (RuntimeException e) {
      log.warn("[Fail Getting Cloth From Url] Retry count: {}", retryCount);
      throw e;
    }

  }

  @Recover
  @Transactional
  public ClothesDto recover(RuntimeException e, String url) {
    log.warn("[Recover] Retry failed for URL: {}", url);
    throw new ExtractionException(url);
  }

  /**
   * 의상 수정
   *
   * @param clothesId 수정 요청 ID
   * @param request   수정 요청 DTO
   * @return 의상 DTO
   */
  @Override
  @Transactional
  public ClothesDto update(UUID clothesId, ClothesUpdateRequest request, MultipartFile image) {
    log.info("[Start Updating Cloth] ID: {}, Cloth Name: {}", clothesId, request.name());
    Cloth cloth = clothRepository.findByIdWithAttributes(clothesId)
        .orElseThrow(() -> {
          log.warn("[Fail Updating Cloth] ID: {}, Cloth Name: {}", clothesId, request.name());
          return new ClothNotFoundException();
        });

    // 썸네일 이미지가 수정사항에 있다면 새로 업로드 후 갱신
    if (image != null && !image.isEmpty()) {
      //기존 이미지 삭제
      String oldImageUrl = cloth.getClothesImageUrl();
      String uploadKey =  processAndUploadImage(image, ImageProcessingType.CLOTH);
      String uploadUrl = imageStorage.get(uploadKey);
      if (oldImageUrl != null) {
        try {
          imageStorage.delete(oldImageUrl);
          log.info("[Updating Cloth] Delete Old Image: {}", oldImageUrl);
        } catch (Exception e) {
          log.warn("[Fail Updating Cloth] Fail Deleting Old Image: {}", oldImageUrl);
          imageStorage.delete(uploadUrl);
          throw new S3DeleteException();
        }
        log.info("[Updating Cloth] Change ThumbNail Image: {}", uploadUrl);
        cloth.updateImageUrl(uploadKey);
      }
    }

    String imageUrl =
        cloth.getClothesImageUrl() != null ? imageStorage.get(cloth.getClothesImageUrl())
            : null;

    //이름을 수정할 경우
    if (request.name() != null) {
      cloth.updateName(request.name());
    }
    //타입을 수정할 경우
    if (request.type() != null) {
      cloth.updateType(request.type());
    }
    //속성 수정 경우
    List<UUID> attrIds = request.attributes().stream()
        .map(ClothesAttributeDto::definitionId)
        .toList();
    List<Attribute> attributes = attributeRepository.findAllById(attrIds);

    if (request.attributes() != null) {
      cloth.clearAttributes();
      Map<UUID, Attribute> attributeMap = attributes.stream()
          .collect(Collectors.toMap(Attribute::getId, Function.identity()));

      applyAttributesToCloth(request.attributes(), attributeMap, cloth);

    }
    User user = cloth.getUser();
    if (user != null) {
      aiRecommendationService.evictRecommendationCache(user);
    }
    log.info("[Updating Cloth Completed] ID : {}, Name: {}", clothesId, cloth.getName());
    return clothMapper.toDto(cloth, imageUrl);
  }

  @Override
  @Transactional(readOnly = true)
  public PageResponse<ClothesDto> searchClothes(ClothesSearchRequest request) {
    log.info("[Start Searching Cloth] ownerId: {}, typeEqual: {}, limit: {}",
        request.ownerId(), request.typeEqual(), request.limit());
    Instant cursor = null;
    if (request.cursor() != null && !request.cursor().isBlank()) {
      try {
        cursor = Instant.parse(request.cursor());
      } catch (DateTimeParseException e) {
        throw new IllegalArgumentException("Unsupported cursor: " + request.cursor());
      }
    }

    UUID idAfter = request.idAfter();
    int limit = request.limit();
    ClothType typeEqual = request.typeEqual();
    UUID ownerId = request.ownerId();

    Slice<Cloth> clothes = clothRepository.searchCloths(cursor, idAfter, limit, typeEqual, ownerId);
    List<Cloth> clothesList = clothes.getContent();
    log.debug("[Query Result] Total Count: {}, hasNext: {}", clothesList.size(), clothes.hasNext());

    //toDto : N+1문제 해결위해 한번에 갖고오기
    List<UUID> ids = clothesList.stream()
        .map(Cloth::getId)
        .toList();
    List<Cloth> clothesWithAttrs = clothRepository.findAllByIdWithAttributes(ids);

    List<ClothesDto> data = clothesWithAttrs.stream()
        .map(cloth -> {
          String imageUrl =
              cloth.getClothesImageUrl() != null
                  ? imageStorage.get(cloth.getClothesImageUrl())
                  : null;
          return clothMapper.toDto(cloth, imageUrl);
        })
        .toList();
    log.debug("[Response Result] Count Changed To ClothesDto: {}", data.size());

    Cloth last =
        (clothesList.size() > 0) ? clothesList.get(clothesList.size() - 1) : null;

    Instant nextCursor = (last != null) ? last.getCreatedAt() : null;
    UUID nextIdAfter = (last != null) ? last.getId() : null;

    Long totalCount = clothRepository.getTotalCount(ownerId, typeEqual);

    return new PageResponse<>(
        data,
        nextCursor,
        nextIdAfter,
        clothes.hasNext(),
        totalCount,
        Cloth.FIELD_CREATED_AT,
        SortDirection.DESCENDING.name()
    );
  }

  /**
   * 의상 삭제
   *
   * @param clothesId 의상 ID
   */
  @Override
  @Transactional
  public void delete(UUID clothesId) {
    log.info("[Start Deleting Cloth] ID: {}", clothesId);
    Cloth cloth = clothRepository.findById(clothesId)
        .orElseThrow(() -> {
          log.warn("[Fail Deleting Cloth] Cloth Not Found ID: {}", clothesId);
          return new ClothNotFoundException();
        });

    // 썸네일 이미지가 있다면 S3에서 삭제
    if (cloth.getClothesImageUrl() != null) {
      log.debug("[Request Deleting S3 Image] Key: {}", cloth.getClothesImageUrl());
      try {
        imageStorage.delete(cloth.getClothesImageUrl());
        log.info("[Delete Cloth] Deleting S3 ThumbNail Completed: {}", cloth.getClothesImageUrl());
      } catch (Exception e) {
        log.warn("[Fail Deleting Cloth] Fail Deleting S3 ThumbNail: {}",
            cloth.getClothesImageUrl());
        throw new S3DeleteException();
      }
    }
    clothRepository.delete(cloth);
    User user = cloth.getUser();
    if (user != null) {
      aiRecommendationService.evictRecommendationCache(user);
    }
    log.info("[Deleting Cloth Completed] ID: {}", clothesId);
  }

  private static void applyAttributesToCloth(List<ClothesAttributeDto> attributeDtos,
      Map<UUID, Attribute> attrMap,
      Cloth cloth) {
    for (ClothesAttributeDto dto : attributeDtos) {
      Attribute attribute = attrMap.get(dto.definitionId());
      if (attribute == null) {
        log.warn("[Fail Applying Attributes To Cloth] Attribute Not Found, ID : {}",
            dto.definitionId());
        throw new AttributeNotFoundException();
      }
      if (!attribute.getSelectableValues().contains(dto.value())) {
        log.warn("[Fail Applying Attributes To Cloth] Value Not Found, ID : {}",
            dto.definitionId());
        throw new InvalidAttributeValueException();
      }

      ClothWithAttributes attr = ClothWithAttributes.builder()
          .value(dto.value())
          .attribute(attribute)
          .cloth(cloth)
          .build();

      cloth.addAttribute(attr);
    }
    log.debug("[Applying Attributes Completed]");

  }

}

