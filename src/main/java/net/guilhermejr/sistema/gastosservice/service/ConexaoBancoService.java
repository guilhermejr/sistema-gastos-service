package net.guilhermejr.sistema.gastosservice.service;

import lombok.RequiredArgsConstructor;
import net.guilhermejr.seguranca.jwt.AuthenticationCurrentUserService;
import net.guilhermejr.sistema.gastosservice.api.response.ConexaoBancoItemResponse;
import net.guilhermejr.sistema.gastosservice.api.response.ConexaoBancoResponse;
import net.guilhermejr.sistema.gastosservice.client.PluggyClient;
import org.springframework.stereotype.Service;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Quando a Pluggy atualizou os dados do banco pela última vez, e o que precisa de atenção:
 * erro na conexão, atualização automática desligada, dados velhos ou consentimento vencendo.
 *
 * <p>Com mais de uma conexão (um banco cada), a resposta junta todas: a atualização mais
 * antiga, a próxima mais cedo, o consentimento que vence primeiro, a primeira situação com
 * erro, e os alertas de cada uma com o nome do banco na frente (o das contas dela).
 */
@RequiredArgsConstructor
@Service
public class ConexaoBancoService {

    /** A atualização é diária; passou disso com folga, algo parou. */
    static final Duration ATRASO = Duration.ofHours(26);
    static final Duration AVISO_CONSENTIMENTO = Duration.ofDays(30);
    private static final Set<String> COM_ERRO = Set.of("LOGIN_ERROR", "OUTDATED", "WAITING_USER_INPUT");
    private static final ZoneId FUSO = ZoneId.of("America/Bahia");
    private static final DateTimeFormatter DATA_HORA = DateTimeFormatter.ofPattern("dd/MM/yyyy 'às' HH:mm");
    private static final DateTimeFormatter DATA = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private final PluggyClient pluggyClient;
    private final AuthenticationCurrentUserService authenticationCurrentUserService;
    private final Clock clock;

    public ConexaoBancoResponse conexao() {

        UUID usuario = authenticationCurrentUserService.getCurrentUser().getId();
        if (!pluggyClient.liberadoPara(usuario)) {
            return new ConexaoBancoResponse(false, null, null, null, null, List.of(), List.of());
        }
        PluggyClient.Sessao sessao = pluggyClient.autenticar(usuario);
        List<PluggyClient.Item> itens = pluggyClient.itens(sessao);
        Map<String, String> bancos = itens.size() > 1
                ? pluggyClient.contas(sessao).stream().collect(Collectors.toMap(PluggyClient.Conta::itemId, PluggyClient.Conta::banco, (a, b) -> a))
                : Map.of();
        return juntar(itens, bancos, clock.instant());

    }

    /** {@code bancos}: o nome do banco de cada conexão, pelo id; só usado com mais de uma. */
    static ConexaoBancoResponse juntar(List<PluggyClient.Item> itens, Map<String, String> bancos, Instant agora) {

        String status = itens.stream().map(PluggyClient.Item::status).filter(COM_ERRO::contains).findFirst()
                .orElse(itens.isEmpty() ? null : itens.getFirst().status());
        List<String> alertas = itens.stream()
                .flatMap(item -> alertas(item, agora).stream()
                        .map(alerta -> itens.size() > 1 ? bancos.getOrDefault(item.id(), "Banco") + ": " + alerta : alerta))
                .toList();
        List<ConexaoBancoItemResponse> conexoes = itens.stream()
                .map(item -> new ConexaoBancoItemResponse(itens.size() > 1 ? bancos.getOrDefault(item.id(), "Banco") : null,
                        item.status(), utc(item.lastUpdatedAt()), utc(item.nextAutoSyncAt()), utc(item.consentExpiresAt())))
                .toList();
        return new ConexaoBancoResponse(true, status,
                menor(itens, PluggyClient.Item::lastUpdatedAt), menor(itens, PluggyClient.Item::nextAutoSyncAt),
                menor(itens, PluggyClient.Item::consentExpiresAt), alertas, conexoes);

    }

    private static LocalDateTime menor(List<PluggyClient.Item> itens, Function<PluggyClient.Item, OffsetDateTime> campo) {
        return itens.stream().map(campo).filter(Objects::nonNull).min(Comparator.naturalOrder())
                .map(ConexaoBancoService::utc).orElse(null);
    }

    static List<String> alertas(PluggyClient.Item item, Instant agora) {

        List<String> alertas = new ArrayList<>();
        if (COM_ERRO.contains(item.status())) {
            alertas.add("A conexão com o banco precisa de atenção no Meu Pluggy (situação " + item.status() + ").");
        }
        if (item.autoSyncDisabledAt() != null) {
            alertas.add("A atualização automática da Pluggy foi desligada. Atualize a conexão no Meu Pluggy.");
        }
        if (item.lastUpdatedAt() != null && item.lastUpdatedAt().toInstant().plus(ATRASO).isBefore(agora)) {
            alertas.add("Os dados do banco não são atualizados na Pluggy desde "
                    + item.lastUpdatedAt().atZoneSameInstant(FUSO).format(DATA_HORA) + ".");
        }
        if (item.consentExpiresAt() != null && item.consentExpiresAt().toInstant().minus(AVISO_CONSENTIMENTO).isBefore(agora)) {
            alertas.add("O consentimento com o banco vence em " + item.consentExpiresAt().atZoneSameInstant(FUSO).format(DATA)
                    + ". Renove no Meu Pluggy.");
        }
        return alertas;

    }

    private static LocalDateTime utc(OffsetDateTime dataHora) {
        return dataHora == null ? null : LocalDateTime.ofInstant(dataHora.toInstant(), ZoneOffset.UTC);
    }

}
