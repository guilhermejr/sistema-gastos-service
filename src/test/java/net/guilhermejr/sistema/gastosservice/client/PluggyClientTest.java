package net.guilhermejr.sistema.gastosservice.client;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public class PluggyClientTest {

    @Test
    @DisplayName("Tira o cursor do next, mantendo + / = do base64")
    public void cursor_do_next() {

        Assertions.assertEquals("MjAy+MC0x/MC==",
                PluggyClient.cursor("?accountId=562b795d-1653-429f-be86-74ead9502813&after=MjAy+MC0x/MC=="));

    }

    @Test
    @DisplayName("Decodifica o cursor que vem codificado no next")
    public void cursor_codificado() {

        Assertions.assertEquals("MjAy+MC0x/MC==", PluggyClient.cursor("?accountId=abc&after=MjAy%2BMC0x%2FMC%3D%3D"));

    }

    @Test
    @DisplayName("Sem next, acabou")
    public void sem_next() {

        Assertions.assertNull(PluggyClient.cursor(null));
        Assertions.assertNull(PluggyClient.cursor(""));
        Assertions.assertNull(PluggyClient.cursor("?accountId=abc"));

    }

    @Test
    @DisplayName("Lê o limite do cartão em creditData")
    public void limite_da_conta() {

        String json = """
                {"results":[{"id":"c1","type":"CREDIT","name":"PERSONNALITE MC BLACK","balance":14620.58,
                  "creditData":{"level":"BLACK","creditLimit":15500,"availableCreditLimit":879.42,"minimumPayment":702.01}}]}
                """;

        PluggyClient.Conta conta = JsonMapper.builder().build().readValue(json, PluggyClient.PaginaContas.class).results().getFirst();

        Assertions.assertEquals(new BigDecimal("15500"), conta.creditData().creditLimit());
        Assertions.assertEquals(new BigDecimal("879.42"), conta.creditData().availableCreditLimit());

    }

    @Test
    @DisplayName("Cada usuário com as credenciais e as conexões dele")
    public void credenciais_por_usuario() {

        MockEnvironment ambiente = new MockEnvironment()
                .withProperty("pluggy.usuarios.f492a341-5102-44ab-bcfa-d47093861865.clientId", "id")
                .withProperty("pluggy.usuarios.f492a341-5102-44ab-bcfa-d47093861865.clientSecret", "segredo")
                .withProperty("pluggy.usuarios.f492a341-5102-44ab-bcfa-d47093861865.itens", "item-itau, item-nubank")
                .withProperty("pluggy.usuarios.70d740b7-e632-4c95-b0a7-d824e7aacb4b.clientId", "outro-id")
                .withProperty("pluggy.usuarios.70d740b7-e632-4c95-b0a7-d824e7aacb4b.clientSecret", "outro-segredo")
                .withProperty("pluggy.usuarios.70d740b7-e632-4c95-b0a7-d824e7aacb4b.itens", "item-personnalite");

        PluggyClient pluggyClient = new PluggyClient(ambiente);

        Assertions.assertTrue(pluggyClient.liberadoPara(UUID.fromString("f492a341-5102-44ab-bcfa-d47093861865")));
        Assertions.assertTrue(pluggyClient.liberadoPara(UUID.fromString("70d740b7-e632-4c95-b0a7-d824e7aacb4b")));
        Assertions.assertFalse(pluggyClient.liberadoPara(UUID.fromString("00000000-0000-0000-0000-000000000001")));

    }

    @Test
    @DisplayName("Credenciais incompletas não liberam ninguém")
    public void credenciais_incompletas() {

        MockEnvironment ambiente = new MockEnvironment()
                .withProperty("pluggy.usuarios.f492a341-5102-44ab-bcfa-d47093861865.clientId", "id")
                .withProperty("pluggy.usuarios.f492a341-5102-44ab-bcfa-d47093861865.itens", "item-itau");

        PluggyClient pluggyClient = new PluggyClient(ambiente);

        Assertions.assertFalse(pluggyClient.liberadoPara(UUID.fromString("f492a341-5102-44ab-bcfa-d47093861865")));

    }

    @Test
    @DisplayName("O banco da conta vem do código no número para transferência; desconhecido, o nome da conta")
    public void banco_da_conta() {

        String json = """
                {"results":[
                  {"id":"a","itemId":"i1","type":"BANK","subtype":"SAVINGS_ACCOUNT","name":"itau","bankData":{"transferNumber":"341/0221/00000716-4"}},
                  {"id":"b","itemId":"i2","type":"BANK","name":"Nu Pagamentos S.A.","bankData":{"transferNumber":"260/0001/89243728-2"}},
                  {"id":"c","itemId":"i3","type":"CREDIT","name":"Cartão X","bankData":null}]}
                """;

        List<PluggyClient.Conta> contas = JsonMapper.builder().build().readValue(json, PluggyClient.PaginaContas.class).results();

        Assertions.assertEquals("i1", contas.get(0).itemId());
        Assertions.assertEquals("SAVINGS_ACCOUNT", contas.get(0).subtype());
        Assertions.assertEquals("Itaú", contas.get(0).banco());
        Assertions.assertEquals("Nubank", contas.get(1).banco());
        Assertions.assertEquals("Cartão X", contas.get(2).banco());

    }

}
