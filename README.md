# AutoSell
A Paper 26.4 companion for the supplied SimplisticShops `26.4-economy-2.1.1` JAR.

## Installation
Build using Java 25 and Maven (`mvn clean verify`) or the included GitHub Actions workflow. Install the resulting `AutoSell-1.0.0.jar` alongside SimplisticShops, Vault, and a functioning Vault economy provider. Restart Paper.

## Commands
- `/autosell` — toggle normal mode on/off.
- `/autosell on` — sell eligible plain items in all 36 storage slots (including hotbar), excluding metadata-bearing items and configured protected materials.
- `/autosell all` — explicitly allow selling every shop-matching item in the 36 storage slots, including matching custom items. Armor/offhand remain excluded.
- `/autosell off` — disable.
- `/autosell status` — show saved mode.

Off by default; settings are persisted by UUID. Permissions: `autosell.use`, `autosell.all` (both default true, configurable via LuckPerms). Checks every 40 ticks by default in Survival/Adventure, outside inventory GUIs and with an empty cursor. Both modes sell only when all 36 storage slots are occupied (partial stacks count as occupied). There is no separate price config. Only player inventory is scanned, not AutoMiner barrels or other containers.

## Integration details and limitations
The supplied JAR exposes no public sale API. Its exact private `sellPrice(Player,ItemStack)` and `sellItems(Player,Inventory,boolean)` methods are used reflectively, with a filtered live inventory view. This preserves the shop's permission checks, exact matching, recipe price guard and actual Vault payment/removal sequence. The plugin refuses incompatible versions and halts after an unexpected bridge error. No copy of SimplisticShops or Vault is included. The bridge is tied to the inspected implementation; test against a backup server before using on a live economy. It does not independently guarantee transaction atomicity across crashes or third-party economy failures. No Folia support.

Source and workflow supplied; real Paper compilation and runtime integration have not yet been verified.
