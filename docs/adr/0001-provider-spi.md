# 0001. Provider SPI

Accepted for 0.1.0.

A common provider wire DTO would force both simulators to expose assumptions from one adapter. Instead, the provider SPI uses one durable command and one normalized evidence model. The adapters map distinct paths, idempotency headers, HTTP codes and payloads into that model. Provider money and references are reconciled with the original command before the application applies any settled outcome.

Sharing the protocol codecs with the simulator gives a small, inspectable synthetic contract. Tests probe raw provider paths and explicit expected fields and exercise the actual HTTP transport. Integrating a real provider would call for independent contract fixtures and a review of its operational guarantees.
