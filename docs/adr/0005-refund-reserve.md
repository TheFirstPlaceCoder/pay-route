# 0005. Refund reservations

Accepted for 0.1.0.

A balance calculated only from succeeded refunds allows parallel refunds to overspend the capture. Each refund acceptance holds the payment row and allocates its amount against the captured, refunded and reserved columns. PostgreSQL also enforces that the refunded and reserved sum stays below or equal to capture. All refunds use the successful provider and its original reference.

A confirmed success consumes the reserve and increases the refunded balance. A confirmed failure releases it. UNKNOWN retains it, so a long dispute can temporarily reduce the refundable balance.
