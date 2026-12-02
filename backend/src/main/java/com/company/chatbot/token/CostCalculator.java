package com.company.chatbot.token;

import com.company.chatbot.config.AiProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Converts token counts into an estimated cost using configured per-1K-token prices.
 * Input and output tokens are priced separately; per-model overrides take precedence over the defaults.
 */
@Component
public class CostCalculator {

    private final AiProperties properties;

    public CostCalculator(AiProperties properties) {
        this.properties = properties;
    }

    public AiProperties.Price priceFor(String model) {
        AiProperties.Pricing pricing = properties.getPricing();
        if (model != null && pricing.getModels() != null && pricing.getModels().containsKey(model)) {
            return pricing.getModels().get(model);
        }
        return pricing;
    }

    public double cost(String model, long inputTokens, long outputTokens) {
        AiProperties.Price price = priceFor(model);
        BigDecimal in = BigDecimal.valueOf(inputTokens).multiply(BigDecimal.valueOf(price.getInputCostPer1kTokens()));
        BigDecimal out = BigDecimal.valueOf(outputTokens).multiply(BigDecimal.valueOf(price.getOutputCostPer1kTokens()));
        return in.add(out).divide(BigDecimal.valueOf(1000), 8, RoundingMode.HALF_UP).doubleValue();
    }

    public String currency() {
        return properties.getPricing().getCurrency();
    }
}
