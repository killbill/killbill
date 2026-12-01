# T3 de Verificação e Validação de Software

Guilherme do Amaral e João Lucas Gomes — PUCRS.

A jornada verifica o consumo parcial de crédito por uma conta filha, a transferência do saldo remanescente para a conta pai, a rejeição de uma repetição sem crédito e o consumo do crédito pela conta pai.

## Versão e código

- Original: https://github.com/killbill/killbill
- Base: tag `killbill-0.24.22`, commit `4f3fa45dbb044ed5d65cccebb0beadbc5d1b2899`.
- Implementação dos testes: commit `9a55e67f9f76ffb3b4c5172d08c7288239a54422`.
- Fork: https://github.com/GuilhermeTerre/killbill/tree/t3-validacao
- Relatório e matriz: diretório `t3/deliverables`.
- Vídeo: https://youtu.be/ZqMHDjWHbEk?si=Bar4lcHfB-qpkFcR. A gravação pelos integrantes e a publicação estão pendentes.

## Ambiente validado

macOS 26.6.2, ARM64; Amazon Corretto 17.0.13; Maven 3.9.16; TestNG 7.3.0; Mockito 5.3.1; H2 2.2.220; Jetty 10.0.16; JaCoCo 0.8.12. O projeto compila com source/target 11. Os comandos foram executados com JDK 17.

O perfil `h2` inicia um banco em memória, instala o esquema e limpa as tabelas entre os testes. O teste de sistema inicia o servidor HTTP real e usa o cliente Java oficial. A fixture substitui o provedor de pagamentos por um dublê. A jornada usa créditos internos e contas sem meio de pagamento, portanto não depende de uma adquirente. Docker e banco externo não são necessários para os comandos abaixo. As portas locais utilizadas pelas fixtures precisam estar livres e autorizadas pelo ambiente.

## Execução

```bash
git clone --branch t3-validacao https://github.com/GuilhermeTerre/killbill.git
cd killbill
# No macOS com JDK 17 instalado
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
java -version
mvn -version
bash t3/run-tests.sh build
bash t3/run-tests.sh unit
bash t3/run-tests.sh integration
bash t3/run-tests.sh system
bash t3/run-tests.sh regression
bash t3/run-tests.sh coverage
```

No Linux/Windows, configure `JAVA_HOME` para o JDK 17 da máquina e execute o script em Bash. `bash t3/run-tests.sh all` executa toda a sequência. O primeiro build requer acesso aos repositórios Maven e pode demorar para baixar dependências.

`T3_MAVEN_REPO` permite apontar para um cache Maven específico. `T3_EVIDENCE_DIR` altera o diretório de saída dos logs. Se omitidos, valem o cache padrão do Maven e `t3/execution`. O script registra cada comando exato em `.command`, o log em `.log` e os XMLs do Surefire/TestNG em subdiretórios. A cobertura HTML fica em `invoice/target/site/jacoco/index.html` e o XML é copiado para as evidências.

O script desabilita verificações auxiliares de dependências, licenças e análise estática para focar compilação e testes. O build inicial com essas verificações habilitadas também concluiu com sucesso. `-DskipTests` é utilizado somente no modo `build`; os demais modos executam as asserções.

## Resultados registrados em 30/11/2026

| Execução | Aprovados | Falhas | Skipped | Ignored no TestNG |
|---|---:|---:|---:|---:|
| Unitários novos | 11 | 0 | 0 | 0 |
| Integração nova | 3 | 0 | 0 | 0 |
| Sistema novo | 1 | 0 | 0 | 0 |
| Regressão de invoice | 28 | 0 | 0 | 4 |
| Regressão HTTP selecionada | 3 | 0 | 0 | 27 |
| Nova execução instrumentada de invoice | 14 | 0 | 0 | 0 |

A última linha repete os 11 unitários e três de integração para medir cobertura. Os 27 ignored do teste HTTP decorrem da seleção de três métodos da classe. O XML de invoice registra quatro ignored, sem identificação individual nesse relatório XML. Nenhum caso ignorado conta como aprovado. Os logs usam UTC internamente; a execução ocorreu em 30/11 no fuso America/Sao_Paulo.

A primeira tentativa HTTP no sandbox falhou ao abrir a porta local do H2 e inicializar o Mockito. A repetição com permissão local concluiu com sucesso. Consulte `evidence/baseline-system.log` e `evidence/baseline-system-unrestricted.log`.

## Fronteiras e limites

O cenário foi buscado na tag analisada, na branch master inspecionada e na suíte Ruby oficial, commit `99c28215960eea97190caad9d727633ee3aad67c`. A sequência completa não foi encontrada nesse escopo. Há testes existentes de transferência integral e de consumo de crédito, descritos no relatório.

A aprovação abrange os casos executados com H2. A suíte não demonstra equivalência com MySQL/PostgreSQL, comportamento concorrente nem disponibilidade sob carga. Nenhuma mudança de código de produção foi necessária.
