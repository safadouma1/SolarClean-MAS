# ☀️🚁 SolarClean-MAS — Drones nettoyeurs de panneaux solaires

**Système multi-agent (JADE) + IA agentique (LLM, outils, RAG)** · Mini-projet TP3 – IAD · Institut Supérieur d'Informatique · A.U. 2026/2027

Une flotte de **drones autonomes** nettoie les panneaux d'une ferme photovoltaïque ou les miroirs d'une **centrale solaire à
tour (CSP)**, dans **6 environnements**. Les agents se partagent des ressources limitées : batterie, eau et **2 stations
seulement**. Ils s'attribuent les tâches par **Contract Net**, négocient pour sortir des **interblocages**, et sont supervisés
par des **agents LLM** qui raisonnent, utilisent des outils et consultent des manuels (RAG) et le Web.

## 🎬 Démonstration

![Démonstration de SolarClean-MAS en 3D](docs/media/demo-SolarClean-MAS.gif)

*Centrale à tour CSP : miroirs orientés vers la tour, suivi d'un drone. Puis tempête de sable dans le désert, flotte mise à
l'abri par le superviseur IA. Puis ferme en terrasses en montagne.*
▶️ Vidéo en meilleure qualité : [`docs/media/demo-SolarClean-MAS.mp4`](docs/media/demo-SolarClean-MAS.mp4)

> 💡 Pour avoir un **lecteur vidéo intégré** dans la page GitHub : ouvrez le README en modification sur github.com,
> **glissez-déposez** le fichier `.mp4` dans l'éditeur, puis enregistrez. GitHub crée alors un lecteur vidéo à la place du lien.

| Centrale à tour (CSP) | Montagne en terrasses (Chine) |
|---|---|
| ![CSP](docs/figures/3d_csp.png) | ![Montagne](docs/figures/3d_mountain.png) |

---

## 🚀 Ouvrir le projet (à faire à chaque fois)

**Prérequis (une seule fois)** : Java **11 ou plus récent** (JDK 17 ou 21 conseillé, par exemple Eclipse Temurin). Vérifiez
avec `java -version`. JADE est **déjà inclus** dans `lib/jade.jar`.

| Étape | Windows **PowerShell** | Windows **cmd** | Linux / macOS |
|---|---|---|---|
| 1. Aller dans le dossier | `cd C:\...\SolarClean-MAS` | `cd C:\...\SolarClean-MAS` | `cd .../SolarClean-MAS` |
| 2. Accents corrects | `chcp 65001` | `chcp 65001` | — |
| 3. Compiler (1re fois) | `.\build.bat` | `build.bat` | `./build.sh` |
| 4. Lancer en **3D** | `.\run3d.bat` | `run3d.bat` | `./run3d.sh` |
| 5. Ouvrir | `http://localhost:8090` | `http://localhost:8090` | `http://localhost:8090` |

Pour arrêter : **Ctrl + C**. Si le port 1099 est déjà utilisé, une ancienne simulation tourne encore :
`taskkill /F /IM java.exe` (Windows).

**Sans Java** : double-cliquez sur [`docs/SolarClean-3D-replay.html`](docs/SolarClean-3D-replay.html). C'est la vue 3D
avec 6 simulations enregistrées.

📘 **Guide complet et détaillé** : [`Guide_detaille_SolarClean-MAS.docx`](Guide_detaille_SolarClean-MAS.docx), qui
explique tout le travail, chaque agent, chaque fichier et la préparation de la soutenance.
📄 **Rapport de synthèse** : [`Rapport_SolarClean-MAS.pdf`](Rapport_SolarClean-MAS.pdf).

### Autres modes de lancement

| Pour… | Commande (PowerShell : ajoutez `.\` devant) |
|---|---|
| Fenêtre Swing classique | `run.bat` |
| Outils JADE : RMA (liste des agents) et Sniffer (messages ACL) | `run.bat --rma --sniffer` |
| Centrale à tour CSP | `run3d.bat --env CSP` |
| 4 chefs de zone LLM (architecture décentralisée) | `run3d.bat --architecture DECENTRAL` |
| Avec un **vrai LLM** | `run3d.bat --supervisor LLM` (voir plus bas) |
| Campagne d'expériences (180 simulations) | `experiments.bat` |

Options principales :
- `--env DESERT|COASTAL|URBAN|SNOW|MOUNTAIN|CSP`
- `--drones 1..9`
- `--strategy NONE|RANDOM|NEAREST|CNP`
- `--supervisor NONE|MOCK|LLM`
- `--architecture CENTRAL|DECENTRAL`
- `--ticks 900`, `--tick-ms 150`, `--seed 42`
- `--web-port 8090`, `--record replay.json`, `--supervisor-period 30`, `--test-llm`

---

## 🧠 Ce que le projet démontre (sujet du TP)

| Notion du TP | Mise en œuvre |
|---|---|
| Résolution distribuée, ressources limitées | Batterie et eau par drone, **2 stations** partagées. Objectif : maximiser l'énergie produite |
| Agents réactifs, obstacles, interblocage | Évitement réactif dans A*, couloirs d'une case, **détection** (graphe d'attente) et **résolution négociée** des interblocages |
| FIPA-ACL, coopération, coordination | REQUEST, INFORM, CFP, PROPOSE, ACCEPT / REJECT, QUERY_REF. DF (pages jaunes). Barrière de synchronisation |
| Protocoles de négociation | **Contract Net**, FIPA-Request, négociation de priorité, réservation de station, **consensus par vote** |
| LLM et Agentic AI : architecture hybride | Agents LLM intégrés à JADE : **boucle ReAct**, **9 outils**, **RAG** (manuels), **Web** (météo et poussière réelles) |
| Collaboration et négociation agentiques | **Centralisée** (1 superviseur) et **décentralisée** (4 chefs de zone LLM qui votent et négocient) |
| Robustesse | Garde-fous sur les outils, nouvel essai après une erreur 429, **repli automatique sur des règles** si le LLM est indisponible |
| Technologies solaires | Photovoltaïque, et **CSP** : héliostats, tour, cuve de sels fondus, turbine |

**Résultats (180 simulations, 0 collision)** :
- Contract Net répond **42 % plus vite** que l'allocation au drone le plus proche.
- Les agents IA réduisent de **94 %** l'exposition des drones aux tempêtes et suppriment le gaspillage d'eau.
- L'architecture **décentralisée** obtient la meilleure production moyenne (**75,6 %**).

## 🏗️ Architecture

![Architecture du SMA](docs/figures/architecture.png)

| Agent | Rôle |
|---|---|
| `EnvironmentAgent` | Horloge, physique (salissure, production), contrôle du trafic aérien, détection des interblocages |
| `DroneAgent` ×N | Agent hybride (réactif + délibératif + social) : Contract Net, négociation de passage, réservation de station |
| `CoordinatorAgent` | Attribution des tâches (Contract Net, ou plus proche / aléatoire pour la comparaison) |
| `ZoneSensorAgent` ×4 | Détection de la salissure et demandes de nettoyage (FIPA-Request) |
| `DockStationAgent` ×2 | Ressource partagée limitée (file d'attente, exclusion mutuelle) |
| `WeatherAgent` | Prévisions météo (tempête, vent, neige, brouillard, oiseaux) |
| `SupervisorAgent` | **Superviseur LLM** : raisonnement, outils, RAG, Web |
| `ZoneManagerAgent` ×4 | **Chefs de zone LLM** (architecture décentralisée) : vote et négociation |
| `MonitorAgent` / `Viewer3DAgent` | Interfaces Swing et 3D (Three.js), chat avec le superviseur |

## 🤖 Utiliser un vrai LLM

Sans configuration, le superviseur utilise un **raisonneur simulé** (mode `MOCK`, sans clé, reproductible). Pour un vrai
LLM, définissez 3 variables **dans la même fenêtre** que celle où vous lancez le projet :

**Groq (gratuit, en ligne)** : créez une clé sur https://console.groq.com, rubrique *API Keys*.

```powershell
# PowerShell
$env:LLM_BASE_URL="https://api.groq.com/openai/v1"
$env:LLM_MODEL="openai/gpt-oss-120b"
$env:LLM_API_KEY="gsk_..."
.\test_llm.bat
.\run3d.bat --supervisor LLM
```

```bat
:: cmd (sans guillemets, sans espaces autour du =)
set LLM_BASE_URL=https://api.groq.com/openai/v1
set LLM_MODEL=openai/gpt-oss-120b
set LLM_API_KEY=gsk_...
test_llm.bat
run3d.bat --supervisor LLM
```

**Ollama (gratuit, 100 % local, sans quota)** : installez https://ollama.com, puis lancez `ollama pull llama3.2`.

```powershell
$env:LLM_BASE_URL="http://localhost:11434/v1"
$env:LLM_MODEL="llama3.2"
$env:LLM_API_KEY=""
.\test_llm.bat
.\run3d.bat --supervisor LLM
```

À savoir :
- Avec un modèle local, le projet passe automatiquement en **mode compact** (prompts courts, délai de 5 minutes).
  Pour allonger le délai : `$env:LLM_TIMEOUT="600"`.
- Modèles testés avec succès : `openai/gpt-oss-120b` et `openai/gpt-oss-20b` (Groq), `llama3.2` (Ollama).
- **Quota gratuit (erreur 429)** : le projet réessaie, puis se **replie sur les règles**, si bien que la flotte reste protégée.
  Pour moins d'appels, ajoutez `--supervisor-period 60` et préférez l'architecture centralisée.
- Ne mettez **jamais** votre clé dans un fichier du projet ni sur GitHub.

## 🗂️ Structure

```
SolarClean-MAS/
├── lib/jade.jar                          JADE 4.6 (LGPL)
├── src/main/java/isi/iad/solarclean/
│   ├── Main.java · SimConfig.java · ExperimentRunner.java
│   ├── agents/      les 10 types d'agents JADE
│   ├── llm/         AgenticLoop (ReAct), OpenAiCompatibleClient, MockLlmClient, Tool,
│   │                KnowledgeBase (RAG), WebWeather (Web), LlmSmokeTest
│   ├── model/       FarmMap, EnvironmentProfile, PathFinder (A*), CleaningTask, Position
│   ├── gui/         MonitorFrame, FarmPanel (Swing)
│   └── util/        Msg (ACL + DF), Json, Metrics, EventLog
├── src/main/resources/knowledge/         manuels d'exploitation (base RAG)
├── src/main/resources/web/               interface 3D (Three.js embarqué)
├── docs/SolarClean-3D-replay.html        vue 3D autonome (sans Java)
├── docs/media/                           vidéo et GIF de démonstration
├── docs/figures/                         schémas et captures
├── results/                              résultats (CSV, graphiques, replays)
├── scripts/                              analyse.py, build_standalone.py
├── build / run / run3d / test_llm / experiments   (.bat et .sh)
├── Guide_detaille_SolarClean-MAS.docx    guide complet du travail
└── Rapport_SolarClean-MAS.docx / .pdf    rapport de synthèse
```

## 📜 Licences

- Code du projet : usage pédagogique.
- JADE : LGPL v2.1 (`lib/JADE-LICENSE-LGPL.txt`).
- Three.js : MIT (`src/main/resources/web/lib/THREEJS-LICENSE.txt`).
- Données météo : Open-Meteo (CC BY 4.0) et Copernicus CAMS.
