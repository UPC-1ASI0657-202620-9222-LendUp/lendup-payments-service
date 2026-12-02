package com.lendup.pagos.interfaces.rest;

import com.lendup.pagos.application.exception.NotFoundException;
import com.lendup.pagos.application.port.out.TransactionRepository;
import com.lendup.pagos.config.IntegrationProperties;
import com.lendup.pagos.domain.model.EstadoTransaccion;
import com.lendup.pagos.domain.model.TipoTransaccion;
import com.lendup.pagos.domain.model.TransaccionEconomica;
import com.lendup.pagos.infrastructure.client.SimulatedMercadoPagoAdapter;
import com.lendup.pagos.infrastructure.webhook.WebhookIdempotencyHandler;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.math.RoundingMode;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Simulador de Checkout Pro (solo con MERCADOPAGO_MODE=simulado). Reemplaza la página de Mercado Pago para probar
 * el flujo completo sin credenciales: el "pago" se registra en el adaptador simulado y se procesa por el mismo
 * camino del webhook (registro en notificaciones_proveedor, consulta del pago, auditoría y outbox).
 */
@RestController
@RequestMapping("/api/v1/simulador/mercado-pago")
@ConditionalOnProperty(name = "lendup.integrations.mercado-pago.mode", havingValue = "simulado")
@Tag(name = "Simulador de Mercado Pago (solo desarrollo)")
public class MercadoPagoSimulatorController {
  private final SimulatedMercadoPagoAdapter gateway;
  private final WebhookIdempotencyHandler webhook;
  private final TransactionRepository transactions;
  private final IntegrationProperties.MercadoPago config;

  public MercadoPagoSimulatorController(SimulatedMercadoPagoAdapter gateway, WebhookIdempotencyHandler webhook,
                                        TransactionRepository transactions, IntegrationProperties properties) {
    this.gateway = gateway; this.webhook = webhook; this.transactions = transactions; this.config = properties.mercadoPago();
  }

  @GetMapping(value = "/checkout/{transaccionId}", produces = MediaType.TEXT_HTML_VALUE)
  @SecurityRequirements
  @Operation(summary = "Página de checkout simulada", description = "Es la checkout_url que devuelven POST /pagos y POST /garantias en modo simulado.")
  String checkoutPage(@PathVariable UUID transaccionId) {
    TransaccionEconomica t = find(transaccionId);
    boolean pendiente = t.estado() == EstadoTransaccion.PENDIENTE;
    String action = HtmlUtils.htmlEscape(SimulatedMercadoPagoAdapter.CHECKOUT_PATH + transaccionId);
    String acciones = pendiente
        ? """
          <form method="post" action="%s"><input type="hidden" name="resultado" value="aprobado">
            <button class="primary" type="submit">Aprobar pago</button></form>
          <form method="post" action="%s"><input type="hidden" name="resultado" value="rechazado">
            <button class="secondary" type="submit">Rechazar pago</button></form>
          """.formatted(action, action)
        : "<p class=\"done\">Este pago ya fue procesado: " + estado(t.estado()) + ".</p>" + volver();
    return page("Pago simulado · LendUp", """
        <p class="eyebrow">Pago con Mercado Pago</p>
        <h1>%s</h1>
        <p class="amount">%s</p>
        <dl>
          <div><dt>Concepto</dt><dd>%s</dd></div>
          <div><dt>Estado</dt><dd><span class="badge %s">%s</span></dd></div>
          <div><dt>Referencia</dt><dd class="mono">%s</dd></div>
        </dl>
        <p class="note">Entorno de prueba de LendUp: <strong>no se cobra dinero real</strong>. Al aprobar, el pago se
        procesa igual que si Mercado Pago lo hubiera confirmado.</p>
        %s
        """.formatted(concepto(t.tipo()), monto(t), concepto(t.tipo()), pendiente ? "pending" : "final",
        estado(t.estado()), HtmlUtils.htmlEscape(t.id().toString().substring(0, 8)), acciones));
  }

  @PostMapping("/checkout/{transaccionId}")
  @SecurityRequirements
  @Operation(summary = "Simular el resultado del pago", description = "resultado=aprobado|rechazado. Con notificar=false solo registra el pago, para probar luego el webhook firmado.")
  ResponseEntity<?> pay(@PathVariable UUID transaccionId,
                        @RequestParam(defaultValue = "aprobado") String resultado,
                        @RequestParam(defaultValue = "true") boolean notificar,
                        @RequestHeader(name = "Accept", required = false) String accept) {
    TransaccionEconomica t = find(transaccionId);
    boolean aprobado = !"rechazado".equalsIgnoreCase(resultado);
    var payment = gateway.registrarPago(t.id(), aprobado, t.monto(), t.moneda());
    String estadoWebhook = notificar ? webhook.handleSimulated(payment.paymentId(), MDC.get("correlation_id")).estado() : "NO_NOTIFICADO";
    if (accept != null && accept.contains(MediaType.TEXT_HTML_VALUE)) {
      String back = aprobado ? config.backUrlSuccess() : config.backUrlFailure();
      if (back != null && !back.isBlank()) {
        URI location = UriComponentsBuilder.fromUriString(back).queryParam("payment_id", payment.paymentId())
            .queryParam("status", aprobado ? "approved" : "rejected").queryParam("external_reference", t.id()).build().toUri();
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(location).build();
      }
      return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(page("Pago simulado · LendUp", """
          <p class="eyebrow">Pago con Mercado Pago</p>
          <h1>Pago %s</h1>
          <p class="amount">%s</p>
          <p class="note">%s · referencia <span class="mono">%s</span></p>
          """.formatted(aprobado ? "aprobado" : "rechazado", monto(t), concepto(t.tipo()),
          HtmlUtils.htmlEscape(String.valueOf(payment.paymentId())))));
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("payment_id", payment.paymentId());
    body.put("transaccion_id", t.id());
    body.put("resultado", payment.resultado().name());
    body.put("estado_webhook", estadoWebhook);
    body.put("estado_transaccion", find(transaccionId).estado().name());
    return ResponseEntity.ok(body);
  }

  private String volver() {
    String back = config.backUrlSuccess();
    if (back == null || back.isBlank()) return "";
    String inicio = UriComponentsBuilder.fromUriString(back).replacePath("/").replaceQuery(null).build().toUriString();
    return "<a class=\"secondary link\" href=\"" + HtmlUtils.htmlEscape(inicio) + "\">Volver a LendUp</a>";
  }

  private static String concepto(TipoTransaccion tipo) {
    return switch (tipo) {
      case PAGO_TARIFA -> "Tarifa del préstamo";
      case PAGO_EXTENSION -> "Extensión del préstamo";
      case CONSTITUCION_GARANTIA -> "Garantía del préstamo";
      default -> tipo.name().replace('_', ' ').toLowerCase();
    };
  }

  private static String estado(EstadoTransaccion estado) {
    return switch (estado) {
      case PENDIENTE -> "Pendiente";
      case CONFIRMADA -> "Aprobado";
      case RECHAZADA -> "Rechazado";
      case CANCELADA -> "Cancelado";
      case FALLIDA -> "Fallido";
    };
  }

  private static String monto(TransaccionEconomica t) {
    String simbolo = "PEN".equals(t.moneda()) ? "S/" : HtmlUtils.htmlEscape(t.moneda());
    return simbolo + " " + t.monto().setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  /** Misma paleta que la web de LendUp, sin recursos externos. */
  private static String page(String title, String body) {
    return """
        <!doctype html><html lang="es"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1"><title>%s</title>
        <style>
          *{box-sizing:border-box}
          body{margin:0;min-height:100vh;font-family:system-ui,-apple-system,"Segoe UI",sans-serif;color:#0f1b2d;
            background:linear-gradient(170deg,#0f1b2d 0,#0f1b2d 34%%,#eef3f9 34%%);display:flex;flex-direction:column;
            align-items:center;padding:32px 16px}
          header{width:100%%;max-width:440px;display:flex;justify-content:space-between;align-items:center;color:#fff;
            margin-bottom:24px}
          .brand{font-weight:700;font-size:22px;letter-spacing:-.02em}.brand span{color:#1bb0e0}
          .tag{font-size:12px;font-weight:600;padding:4px 10px;border-radius:999px;background:rgba(255,255,255,.14)}
          main{width:100%%;max-width:440px;background:#fff;border-radius:16px;padding:28px;
            box-shadow:0 20px 50px rgba(15,27,45,.18)}
          .eyebrow{margin:0;font-size:12px;font-weight:700;letter-spacing:.08em;text-transform:uppercase;color:#0b7fa8}
          h1{margin:6px 0 4px;font-size:24px;letter-spacing:-.02em}
          .amount{margin:0 0 20px;font-size:40px;font-weight:700;letter-spacing:-.03em;color:#0b5cad}
          dl{margin:0 0 20px;border-top:1px solid #e3e9f1}
          dl div{display:flex;justify-content:space-between;gap:12px;padding:10px 0;border-bottom:1px solid #e3e9f1}
          dt{color:#5b6b80}dd{margin:0;font-weight:600;text-align:right}
          .mono{font-family:ui-monospace,Consolas,monospace;font-weight:500}
          .badge{display:inline-block;padding:2px 10px;border-radius:999px;font-size:13px}
          .pending{background:#fff4d6;color:#8a5a00}.final{background:#e2f6ec;color:#11683d}
          .note{margin:0 0 20px;padding:12px 14px;border-radius:10px;background:#e8f4fb;color:#24445f;font-size:14px;
            line-height:1.45}
          form{margin:0}
          button,.link{display:block;width:100%%;padding:14px;margin-top:10px;font:600 16px system-ui,sans-serif;
            border-radius:10px;cursor:pointer;text-align:center;text-decoration:none}
          .primary{border:0;background:#009ee3;color:#fff}.primary:hover{background:#0089c6}
          .secondary{border:1px solid #cfd8e3;background:#fff;color:#0f1b2d}.secondary:hover{background:#f4f7fb}
          .done{margin:0;font-weight:600}
          footer{margin-top:16px;font-size:12px;color:#5b6b80}
        </style></head><body>
        <header><div class="brand">Lend<span>Up</span></div><div class="tag">Pago simulado</div></header>
        <main>%s</main>
        <footer>Simulador de Mercado Pago · solo para pruebas</footer>
        </body></html>
        """.formatted(HtmlUtils.htmlEscape(title), body);
  }

  private TransaccionEconomica find(UUID id) {
    return transactions.findTransaccion(id).orElseThrow(() -> new NotFoundException("Transacción no encontrada"));
  }
}
