package com.intentplatform.intentcontrollerms.persistence;

public interface WebhookDeliverySender {

  WebhookDeliveryResult send(String callbackUrl, String payloadBody);
}
