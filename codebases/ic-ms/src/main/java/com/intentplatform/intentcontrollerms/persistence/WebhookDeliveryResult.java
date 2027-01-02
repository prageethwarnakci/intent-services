package com.intentplatform.intentcontrollerms.persistence;

public record WebhookDeliveryResult(int statusCode, String responseBody) {

  public boolean isSuccessful() {
    return statusCode >= 200 && statusCode < 300;
  }
}
