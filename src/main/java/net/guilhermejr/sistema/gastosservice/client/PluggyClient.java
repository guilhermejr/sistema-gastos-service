package net.guilhermejr.sistema.gastosservice.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.extern.log4j.Log4j2;
import net.guilhermejr.sistema.gastosservice.exception.ExceptionDefault;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Leitura dos dados do banco pelo Meu Pluggy (Open Finance). Só lê: autentica, lista as
 * contas das conexões, as faturas e as transações de uma conta.
 *
 * <p>As credenciais do Meu Pluggy são de uma pessoa, e cada usuário tem as suas no Vault
 * ({@code secret/gastos-service}): {@code pluggy.usuarios.<id>.clientId}, {@code .clientSecret}
 * e {@code .itens} (as conexões, uma por banco, separadas por vírgula). Sem credenciais o
 * serviço sobe normalmente e só a integração responde que não está configurada.
 */
@Log4j2
@Component
public class PluggyClient {

    private final RestClient restClient = RestClient.builder().baseUrl("https://api.pluggy.ai").build();
    private final Map<String, Credenciais> credenciais = new HashMap<>();

    public PluggyClient(Environment environment) {
        Binder.get(environment).bind("pluggy.usuarios", Bindable.mapOf(String.class, Credenciais.class))
                .orElse(Map.of())
                .forEach((id, c) -> {
                    if (c.completas()) {
                        credenciais.put(id.toLowerCase(), c);
                    } else {
                        log.warn("Credenciais da Pluggy incompletas para o usuário {}", id);
                    }
                });
    }

    /** Só quem tem credenciais da Pluggy liga cartões e contas ao banco e vê as transações. */
    public boolean liberadoPara(UUID usuario) {
        return credenciais.containsKey(usuario.toString());
    }

    /** Gera a chave de acesso do usuário (vale 2 horas); cada sincronização pede uma. */
    public Sessao autenticar(UUID usuario) {

        Credenciais c = credenciais.get(usuario.toString());
        if (c == null) {
            throw new ExceptionDefault("A integração com o banco não está configurada.");
        }
        Autenticacao autenticacao = chamar(() -> restClient.post().uri("/auth")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("clientId", c.clientId(), "clientSecret", c.clientSecret()))
                .retrieve().body(Autenticacao.class));
        return new Sessao(autenticacao.apiKey(), c.itens());

    }

    /** As contas de todas as conexões do usuário. */
    public List<Conta> contas(Sessao sessao) {

        return sessao.itens().stream()
                .flatMap(item -> chamar(() -> restClient.get().uri("/accounts?itemId={item}", item)
                        .header("X-API-KEY", sessao.chave()).retrieve().body(PaginaContas.class)).results().stream())
                .toList();

    }

    /** As conexões com os bancos: quando a Pluggy buscou os dados, quando busca de novo e se deu erro. */
    public List<Item> itens(Sessao sessao) {

        return sessao.itens().stream()
                .map(item -> chamar(() -> restClient.get().uri("/items/{item}", item)
                        .header("X-API-KEY", sessao.chave()).retrieve().body(Item.class)))
                .toList();

    }

    public List<Fatura> faturas(Sessao sessao, String contaId) {

        return chamar(() -> restClient.get().uri("/bills?accountId={conta}", contaId)
                .header("X-API-KEY", sessao.chave()).retrieve().body(PaginaFaturas.class)).results();

    }

    /**
     * Todas as transações da conta, sem filtro de data: as parcelas futuras vêm com a data
     * em que serão cobradas, e um filtro até hoje as deixaria de fora. Páginas de 500,
     * por cursor: {@code next} traz o {@code after} da próxima página.
     */
    public List<Transacao> transacoes(Sessao sessao, String contaId) {

        List<Transacao> transacoes = new ArrayList<>();
        String after = null;
        do {
            Map<String, String> variaveis = after == null ? Map.of("conta", contaId) : Map.of("conta", contaId, "after", after);
            PaginaTransacoes pagina = chamar(() -> restClient.get()
                    .uri(uri -> {
                        uri.path("/v2/transactions").queryParam("accountId", "{conta}");
                        if (variaveis.containsKey("after")) {
                            uri.queryParam("after", "{after}");
                        }
                        return uri.build(variaveis);
                    })
                    .header("X-API-KEY", sessao.chave()).retrieve().body(PaginaTransacoes.class));
            transacoes.addAll(pagina.results());
            after = cursor(pagina.next());
        } while (after != null);
        return transacoes;

    }

    /**
     * O cursor é base64 e pode ter {@code + / =}: sai decodificado do {@code next} (só os
     * %XX — o "+" literal continua "+") e volta como variável da URI, que o codifica por
     * inteiro. Colado cru na URL, o "+" chegaria à Pluggy como espaço.
     */
    static String cursor(String next) {

        if (next == null || next.isBlank()) {
            return null;
        }
        return UriComponentsBuilder.fromUriString(next).build().getQueryParams().getOrDefault("after", List.of()).stream()
                .findFirst().map(valor -> UriUtils.decode(valor, StandardCharsets.UTF_8)).orElse(null);

    }

    private <T> T chamar(Supplier<T> chamada) {

        try {
            return chamada.get();
        } catch (RestClientException e) {
            log.error("Erro ao consultar a Pluggy: {}", e.getMessage());
            throw new ExceptionDefault("Não foi possível consultar o banco agora. Tente de novo mais tarde.");
        }

    }

    record Credenciais(String clientId, String clientSecret, List<String> itens) {

        boolean completas() {
            return clientId != null && !clientId.isBlank() && clientSecret != null && !clientSecret.isBlank()
                    && itens != null && !itens.isEmpty() && itens.stream().noneMatch(String::isBlank);
        }

    }

    /** A chave de acesso de um usuário e as conexões dele. */
    public record Sessao(String chave, List<String> itens) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Autenticacao(String apiKey) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PaginaContas(List<Conta> results) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PaginaFaturas(List<Fatura> results) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PaginaTransacoes(List<Transacao> results, String next) {}

    /**
     * {@code type}: BANK ou CREDIT; {@code subtype}: CHECKING_ACCOUNT, SAVINGS_ACCOUNT ou
     * CREDIT_CARD — a poupança do Itaú vem com o mesmo nome da conta corrente. Na conta corrente do Itaú, {@code balance} já inclui o
     * que está na aplicação automática.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Conta(String id, String itemId, String type, String subtype, String name, String number, BigDecimal balance,
                        DadosCredito creditData, DadosBancarios bankData) {

        /**
         * O banco da conta, pelo código no número para transferência ("341/0221/…"). O
         * conector de todas as conexões do Meu Pluggy se chama "MeuPluggy", então o nome
         * dele não diz o banco. Código desconhecido: o nome da conta.
         */
        public String banco() {
            String codigo = bankData == null || bankData.transferNumber() == null ? "" : bankData.transferNumber().split("/")[0];
            return BANCOS.getOrDefault(codigo, name);
        }

    }

    private static final Map<String, String> BANCOS = Map.of("001", "Banco do Brasil", "033", "Santander", "077", "Inter",
            "104", "Caixa", "237", "Bradesco", "260", "Nubank", "336", "C6 Bank", "341", "Itaú");

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DadosBancarios(String transferNumber) {}

    /**
     * Limite do cartão; o disponível já desconta as parcelas futuras. {@code balanceDueDate}
     * é o vencimento da última fatura fechada ("aaaa-mm-dd", já no próximo dia útil quando
     * o dia cai em fim de semana ou feriado). O Itaú não informa o fechamento
     * ({@code balanceCloseDate} vem nulo).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DadosCredito(BigDecimal creditLimit, BigDecimal availableCreditLimit, String balanceDueDate) {

        /** O vencimento como data; null quando o banco não informa ou manda algo que não é data. */
        public LocalDate vencimento() {
            if (balanceDueDate == null || balanceDueDate.length() < 10) {
                return null;
            }
            try {
                return LocalDate.parse(balanceDueDate.substring(0, 10));
            } catch (DateTimeParseException e) {
                return null;
            }
        }

    }

    /**
     * {@code status}: UPDATED, UPDATING, LOGIN_ERROR, OUTDATED ou WAITING_USER_INPUT. O Meu
     * Pluggy atualiza sozinho uma vez por dia ({@code nextAutoSyncAt}), 24h depois da última.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Item(String id, String status, String executionStatus, OffsetDateTime lastUpdatedAt, OffsetDateTime nextAutoSyncAt,
                       OffsetDateTime autoSyncDisabledAt, OffsetDateTime consentExpiresAt) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Fatura(String id, OffsetDateTime dueDate) {}

    /**
     * No cartão, {@code amount} é positivo na compra e negativo no estorno e no pagamento;
     * na conta corrente, negativo na saída e positivo na entrada.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Transacao(String id, String description, BigDecimal amount, OffsetDateTime date, String status,
                            String category, DadosCartao creditCardMetadata) {}

    /** {@code billForecastDate} é o mês da fatura, "aaaa-mm". */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DadosCartao(Integer installmentNumber, Integer totalInstallments, OffsetDateTime purchaseDate,
                              String billForecastDate, String billId, String cardNumber) {}

}
