# Moon Client (Minecraft 1.21.11, Fabric)

A schematic autobuilder with smooth camera movement and a varied placing rhythm.
Works in singleplayer worlds (including ones you open to LAN). It does not run on servers.

## Get the .jar (free, nothing to install)
1. Make a new repository on github.com.
2. Unzip this folder, then use "uploading an existing file" and drag in everything inside it,
   including `.github` (on Mac press Cmd+Shift+. to see it).
3. Open the Actions tab and wait for "Build Moon Client" to finish.
4. Open that run and download `moon-client-jar`. Unzip it to get `moon-client-1.0.0.jar`.

## Or build on your PC
Install JDK 21 and Gradle 9.2.1, run `gradle build`, and take the jar from `build/libs`.

## Play
1. Install Fabric Loader for 1.21.11, then put Fabric API and the Moon Client jar in `mods`.
2. Put `.litematic` files in `.minecraft/schematics`.
3. In a world press Right Shift, click a schematic, then Start.
   "Move here" resets the build site to in front of you. "Get blocks" fills your inventory (creative).
   The last button cycles Relaxed, Normal and Focused.
4. To pause, press Right Shift and click Pause.

Keep "Sneak" set to Hold, not Toggle, in the controls menu.

## Limits of this first version
- Creative: it flies, so tall builds work best here.
- Survival: it walks and jumps but does not place scaffolding, so high blocks may be left over.
- Doors, stairs, slabs and facing blocks are handled where a suitable angle exists. Redstone settings,
  water, entities and chest contents are not copied.
