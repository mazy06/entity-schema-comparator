<div align="center">

<img src="docs/icon.svg" alt="" width="96">

# Entity Schema Comparator

**Compare tes entités Hibernate à tes migrations Liquibase, sans base de données : colonnes absentes, types différents, enums refusés.**

[Installation](#installation) · [Utilisation](#utilisation) · [Règles](#règles) · [Limites](#limites)

[![build](https://github.com/mazy06/entity-schema-comparator/actions/workflows/build.yml/badge.svg)](https://github.com/mazy06/entity-schema-comparator/actions/workflows/build.yml)
[![version](https://img.shields.io/github/v/release/mazy06/entity-schema-comparator?label=version)](https://github.com/mazy06/entity-schema-comparator/releases/latest)
![Java 17+](https://img.shields.io/badge/Java-17%2B-orange)
![Hibernate](https://img.shields.io/badge/Hibernate-59666C?logo=hibernate&logoColor=white) ![Liquibase](https://img.shields.io/badge/Liquibase-2962FF?logo=liquibase&logoColor=white)
[![Licence MIT](https://img.shields.io/badge/licence-MIT-lightgrey)](LICENSE)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/apercu-sombre.png">
  <img src="docs/apercu-clair.png" alt="Carte du schéma : chaque carré est une colonne, rouge si aucune migration ne la crée" width="850">
</picture>

[Application de bureau](https://github.com/mazy06/entity-schema-comparator/releases/tag/desktop-1.1.0) · [Code signing policy](CODE_SIGNING.md)

</div>

## Pourquoi

Un champ ajouté dans une entité, la migration oubliée : tout fonctionne sur ton poste, où Hibernate crée le schéma lui-même, et l'application échoue en production. Le réglage `ddl-auto: validate` le détecte, mais seulement au démarrage, avec une vraie base, et il s'arrête au premier écart.

L'outil rejoue tes migrations en mémoire, lit tes entités, et relie chaque champ à sa colonne. Il montre tous les écarts d'un coup, y compris ceux que `validate` ignore, comme une nouvelle valeur d'enum refusée par une contrainte `CHECK`.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/table-sombre.png">
  <img src="docs/table-clair.png" alt="Une table : les champs de l'entité à gauche, reliés aux colonnes des migrations à droite" width="850">
</picture>

## Installation

Il faut Java 17 ou plus. Télécharge `entity-schema-comparator.jar` depuis la [dernière version](https://github.com/mazy06/entity-schema-comparator/releases/latest), ou en ligne de commande :

```bash
curl -LO https://github.com/mazy06/entity-schema-comparator/releases/latest/download/entity-schema-comparator.jar
```

Ce fichier fonctionne seul, sur macOS, Windows et Linux.

## Utilisation

```bash
java -jar entity-schema-comparator.jar ~/mon-projet --format html --output rapport.html
```

Ouvre ensuite `rapport.html`. Pour essayer tout de suite, le dossier `examples` de ce dépôt contient une boutique avec onze écarts volontaires.

| Option | Effet |
|---|---|
| `--format F` | `text` (par défaut), `html`, `json`, `sql` ou `github` |
| `--output FICHIER` | Écrit le rapport dans un fichier |
| `--since REF` | N'affiche que les fichiers modifiés depuis une branche ou un commit Git |
| `--fail-on N` | Code de sortie 1 à partir de `high` (par défaut), `medium`, `low`, ou `never` |
| `--ignore REGLES` | Règles à ignorer, séparées par des virgules |
| `--migrations CHEMIN` | Dossier ou changelog principal, s'il n'est pas dans le projet |
| `--dbms NOM` | Base visée par les changesets : `postgresql` (par défaut), `mysql`, `oracle`… |
| `--param NOM=VALEUR` | Valeur d'un paramètre `${NOM}` des migrations, à répéter si besoin |
| `--naming N` | `spring` (`orderLine` devient `order_line`) ou `jpa` (noms gardés). Deviné par défaut |

### Obtenir la migration manquante

```bash
java -jar entity-schema-comparator.jar ~/mon-projet --format sql --output migration.sql
```

Le fichier est un changelog Liquibase, écrit pour PostgreSQL. Relis-le avant de t'en servir : l'outil ne connaît pas les données déjà présentes.

### Dans GitHub Actions

Avec `--format github`, les problèmes apparaissent directement sur les lignes de la pull request.

```yaml
- uses: actions/checkout@v4
  with:
    fetch-depth: 0
- run: curl -sSLO https://github.com/mazy06/entity-schema-comparator/releases/latest/download/entity-schema-comparator.jar
- run: java -jar entity-schema-comparator.jar . --since origin/main --format github
```

Avec `--since`, seules les entités modifiées sont affichées. Retire l'option pour vérifier aussi les changements faits dans les migrations.

### Ignorer une règle

Ajoute un commentaire sur le champ, ou juste au-dessus :

```java
// schema-ignore ES008 : les anciennes lignes n'ont pas de valeur
@Column(nullable = false)
private String reference;
```

## Ce qui est lu

- **Migrations** : Liquibase en XML, YAML, JSON et SQL, avec `include`, `includeAll`, les paramètres et les blocs `DO` de PostgreSQL. Sans Liquibase, les fichiers Flyway `V1__nom.sql`.
- **Entités** : héritage, `@MappedSuperclass`, `@Embedded` et ses redéfinitions, relations et tables de liaison, `@ElementCollection`, convertisseurs, `@JdbcTypeCode`, annotations sur les champs ou sur les accesseurs.

## Règles

| Règle | Niveau | Problème |
|---|---|---|
| ES001 | Élevé | Table absente des migrations |
| ES002 | Élevé | Colonne absente des migrations |
| ES003 | Élevé | Type incompatible |
| ES004 | Faible ou moyen | Taille d'entier différente (`Long` et `int`) |
| ES005 | Moyen | Texte plus long que la colonne |
| ES006 | Élevé | Colonne obligatoire que l'entité ne remplit pas |
| ES007 | Moyen | Type primitif sur une colonne qui accepte null |
| ES008 | Faible | Champ obligatoire dans le code seulement |
| ES009 | Moyen | Décimales perdues ou nombre trop grand |
| ES010 | Élevé | Valeur d'enum refusée par une contrainte `CHECK` |
| ES011 | Faible | Fuseau horaire absent de la colonne |

## Limites

- Le SQL construit pendant l'exécution (`EXECUTE format(…)`) n'est compris que pour `DROP CONSTRAINT` et `SET NOT NULL`. Le rapport signale les autres.
- Une colonne modifiée sous condition dans un bloc `DO` est signalée au niveau faible, car le résultat dépend de la base.
- Les préconditions de Liquibase ne sont pas évaluées. Les changesets réservés aux contextes `test`, `dev`, `local` et `demo` sont ignorés.
- Les colonnes des vues, les tables `_AUD` d'Envers et les fichiers `orm.xml` ne sont pas vérifiés.
- Seul le code Java est lu, pas Kotlin.

## Développement

```bash
mvn package
```

Le résultat est `target/entity-schema-comparator.jar`.

## Licence

[MIT](LICENSE)
