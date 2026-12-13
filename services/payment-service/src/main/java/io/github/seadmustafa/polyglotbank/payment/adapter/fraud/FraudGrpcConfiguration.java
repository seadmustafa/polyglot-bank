package io.github.seadmustafa.polyglotbank.payment.adapter.fraud;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class FraudGrpcConfiguration {

  @Bean(destroyMethod = "shutdownNow")
  ManagedChannel fraudChannel(
      @Value("${polyglot-bank.fraud.host}") String host,
      @Value("${polyglot-bank.fraud.port}") int port) {
    return ManagedChannelBuilder.forAddress(host, port).usePlaintext().build();
  }
}
