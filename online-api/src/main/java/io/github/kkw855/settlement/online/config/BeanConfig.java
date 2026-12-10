package io.github.kkw855.settlement.online.config;

import io.github.kkw855.settlement.core.card.CardProtector;
import io.github.kkw855.settlement.core.crypto.AesGcmEncryptor;
import io.github.kkw855.settlement.core.crypto.CryptoKeys;
import io.github.kkw855.settlement.core.crypto.HmacHasher;
import io.github.kkw855.settlement.core.message.MessageLogMapper;
import io.github.kkw855.settlement.core.payment.PaymentMapper;
import io.github.kkw855.settlement.core.payment.TxnIdGenerator;
import io.github.kkw855.settlement.online.card.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.ZoneId;

/**
 * Spring을 모르는 클래스(core, online.card)를 빈으로 등록한다.
 *
 * <p>그 클래스들에 {@code @Component}를 붙이지 않고 여기서 만든다. core는 Spring 없이도 쓰고 테스트할 수 있어야 한다.
 */
@Configuration(proxyBeanMethods = false)
class BeanConfig {

  @Bean
  CardCompanyClient cardCompanyClient(CardCompanyProperties properties) {
    return new CardCompanyClient(properties.host(), properties.port(),
      properties.connectTimeout(), properties.readTimeout());
  }

  /**
   * 키가 없거나 형식이 틀리면 여기서 CryptoException이 나서 앱이 뜨지 않는다 (잘못된 설정으로 운영하지 않는다)
   */
  @Bean
  CardProtector cardProtector(CryptoProperties properties) {
    return new CardProtector(
      new AesGcmEncryptor(CryptoKeys.aes(properties.cardEncryptionKey())),
      new HmacHasher(CryptoKeys.hmac(properties.cardHmacKey()))
    );
  }

  /** 모든 시각은 KST로 다룬다 (docs/01-erd.md). 테스트에서는 고정 시계로 바꿀 수 있다. */
  @Bean
  Clock clock() {
    return Clock.system(ZoneId.of("Asia/Seoul"));
  }

  @Bean
  TxnIdGenerator txnIdGenerator(PaymentMapper paymentMapper, Clock clock) {
    return new TxnIdGenerator(paymentMapper, clock);
  }

  @Bean
  MessageLogger messageLogger(MessageLogMapper messageLogMapper) {
    return new MessageLogger(messageLogMapper);
  }

  @Bean
  ApprovalGateway approvalGateway(CardCompanyClient cardCompanyClient, MessageLogger messageLogger,
                                  Clock clock) {
    return new ApprovalGateway(cardCompanyClient, messageLogger, clock);
  }

  @Bean
  CancelGateway cancelGateway(CardCompanyClient cardCompanyClient, MessageLogger messageLogger,
                              Clock clock) {
    return new CancelGateway(cardCompanyClient, messageLogger, clock);
  }

  @Bean
  NetCancelGateway netCancelGateway(CardCompanyClient cardCompanyClient, MessageLogger messageLogger,
                                    Clock clock) {
    return new NetCancelGateway(cardCompanyClient, messageLogger, clock);
  }

  @Bean
  NetCanceller netCanceller(NetCancelGateway netCancelGateway, CardCompanyProperties properties) {
    return new NetCanceller(netCancelGateway, properties.netCancelRetryDelays(), Thread::sleep);
  }
}
