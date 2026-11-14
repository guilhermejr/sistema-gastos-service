package net.guilhermejr.sistema.gastosservice.api.response;

import lombok.*;

import java.time.LocalDateTime;

/** Uma conexão da Pluggy, com um banco. Horários em UTC. */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@ToString
public class ConexaoBancoItemResponse {

    /** Nome do banco; vazio quando a conexão é a única. */
    private String banco;
    private String status;
    private LocalDateTime atualizado;
    private LocalDateTime proximaAtualizacao;
    private LocalDateTime consentimentoExpira;

}
