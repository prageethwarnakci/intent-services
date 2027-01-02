package com.intentplatform.intentdefinitionms.persistence;

public record WebhookDeliveryResult(int statusCode, String responseBody) {

  public boolean isSuccessful() {
    return statusCode >= 200 && statusCode < 300;
  }
}
