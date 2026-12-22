# Recipes

How to use Workflow with something else. Read the [guide](../guide.md) first.

| Recipe | What it shows | Tested here |
|---|---|---|
| [Ktor](ktor.md) | Call a use case from a route and turn its errors into responses | No |
| [Spring Boot](spring.md) | Use cases as beans, called from a controller | No |
| [Transactions](transactions.md) | Where a database transaction goes, and how to tell other systems reliably | No |
| [Metrics](micrometer.md) | Time every use case and step with Micrometer | Yes |
| [Java and blocking callers](java.md) | Call a use case from code that can't suspend | Yes |
| [Input validation](impossible.md) | Turn raw input into valid domain types with impossible | No |

Recipes that say "Not compiled" were checked by reading, against Ktor 3, Spring Boot 3 and 4, Exposed 1 and impossible 0.1.0. Check them against the versions you use.
