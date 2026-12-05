# Procédures de la flotte de drones

## Batterie et autonomie
Un drone doit toujours conserver assez d'énergie pour rejoindre la station la plus proche, avec une marge de 30 %. Un drone inactif dont la batterie est sous 35 % doit être envoyé en station de manière préventive. Avant un aléa annoncé, les drones inactifs sous 70 % de batterie doivent être rechargés en priorité, car les stations seront saturées après l'aléa.

## Stations de recharge et d'eau
La ferme ne dispose que de deux stations, chacune accueillant un seul drone à la fois. Les drones réservent un créneau auprès de la station dont la file d'attente est la plus courte compte tenu de la distance. Une recharge complète batterie et eau prend une dizaine de ticks.

## Mise à l'abri (ground_fleet)
En cas de tempête de sable, de rafales fortes, de chute de neige ou de brouillard épais, la flotte doit être mise à l'abri au moins 5 ticks avant le début de l'événement et jusqu'à sa fin. Les drones se posent sur place ou rejoignent une station s'ils ont besoin de recharge. Les attributions de nouvelles tâches sont gelées pendant la mise à l'abri.

## Interblocages
Les couloirs entre les rangées de panneaux ne font qu'une case de large. Lorsque deux drones se bloquent, ils négocient : le drone de plus faible priorité s'écarte. Un drone en train de nettoyer, en station ou en panne ne s'écarte pas ; les autres le contournent.
